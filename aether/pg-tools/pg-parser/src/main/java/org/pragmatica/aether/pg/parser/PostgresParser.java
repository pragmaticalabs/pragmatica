// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.pg.parser;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.peg.cst.CstArray;
import org.pragmatica.peg.diagnostic.Diagnostic;
import org.pragmatica.peg.token.TokenArray;


/// Facade over the generated PostgreSQL parser.
///
/// The [CstNode] tree below is the ONLY parser shape the rest of pg-tools sees — 22 files across
/// `pg-parser`, `pg-schema` and `pg-codegen` read it and nothing else. It is deliberately
/// independent of peglib's own types so a generator change stays contained here, which is what
/// let the 0.5.x-era self-contained parser be replaced by peglib 0.7.x's tokens-first
/// lexer + parser without touching a single consumer.
///
/// **Shape mapping.** 0.7.x keeps only RULE nodes in the CST and holds tokens in a separate
/// [TokenArray], where the old generator inlined tokens as tree nodes. The converter therefore
/// re-interleaves them: for each rule node it walks that node's token range and emits every
/// token not covered by a child node, in source order, so the reconstructed tree carries the
/// same token children in the same positions as before. Trivia (whitespace and comments) is
/// skipped, as it was previously.
///
/// [CstNode.Terminal] vs [CstNode.Token] preserves the old distinction: an anonymous inline
/// literal from the grammar (`'('`, `','`) is a `Terminal` named `literal`, while a named token
/// rule (`CreateKW`, `UnquotedIdentifier`) is a `Token` named after the rule. 0.7.x spells the
/// former as an `INLINE_…` token kind, which is what [#isInlineLiteral] keys on.
public final class PostgresParser {
    public sealed interface CstNode permits CstNode.Terminal, CstNode.NonTerminal, CstNode.Token, CstNode.Error {
        SourceSpan span();
        String ruleName();

        record Terminal(SourceSpan span, String ruleName, String text) implements CstNode {}

        record NonTerminal(SourceSpan span, String ruleName, List<CstNode> children) implements CstNode {}

        record Token(SourceSpan span, String ruleName, String text) implements CstNode {}

        record Error(SourceSpan span, String skippedText, String expected) implements CstNode {
            @Override
            public String ruleName() {
                return "<error>";
            }
        }
    }

    public record SourceLocation(int line, int column, int offset) {
        public static final SourceLocation START = new SourceLocation(1, 1, 0);
    }

    public record SourceSpan(SourceLocation start, SourceLocation end) {
        public static SourceSpan sourceSpan(SourceLocation start, SourceLocation end) {
            return new SourceSpan(start, end);
        }

        @Override
        public String toString() {
            return start.line() + ":" + start.column() + "-" + end.line() + ":" + end.column();
        }
    }

    /// Prefix the generator gives an anonymous inline literal's token kind.
    private static final String INLINE_PREFIX = "INLINE_";
    private static final String LITERAL_RULE = "literal";

    /// The characters PostgreSQL builds operator names from.
    private static final String OPERATOR_CHARS = "+-*/<>=~!@#%^&|`?";

    /// An operator name holding one of these may end in `+` or `-`; any other may not, so there they start a new one.
    private static final String SIGN_KEEPING_CHARS = "~!@#%^&|`?";

    /// The operators the grammar's expression rules take; see `OtherOp` and the levels below it in `postgres.peg`.
    private static final Set<String> SUPPORTED_OPERATORS = Set.of("=",
                                                                  "<>",
                                                                  "!=",
                                                                  "<",
                                                                  ">",
                                                                  "<=",
                                                                  ">=",
                                                                  "+",
                                                                  "-",
                                                                  "*",
                                                                  "/",
                                                                  "%",
                                                                  "^",
                                                                  "||",
                                                                  "->",
                                                                  "->>",
                                                                  "#>",
                                                                  "#>>",
                                                                  "@>",
                                                                  "<@",
                                                                  "&&",
                                                                  "@@",
                                                                  "@?",
                                                                  "?",
                                                                  "?|",
                                                                  "?&");

    /// Forms PostgreSQL accepts after or between operands that are written with words, which the expression rules do
    /// not take. Each pattern spans the words a parse can fail at: `AT` or `OPERATOR` may first be read as an alias.
    private static final List<Map.Entry<String, Pattern>> WORD_OPERATORS = List.of(wordOperator("COLLATE", "COLLATE\\b"),
                                                                                   wordOperator("AT TIME ZONE",
                                                                                                "AT\\s+TIME\\s+ZONE\\b"),
                                                                                   wordOperator("OPERATOR()",
                                                                                                "OPERATOR\\s*\\("));

    private PostgresParser() {}

    /// The operator written at `offset` of `sql`, when the grammar has no rule for it: a parse that fails there is a
    /// refusal of that operator. Named as PostgreSQL would read it.
    private static Option<String> unsupportedOperator(String sql, int offset) {
        if (!isOperatorChar(sql, offset)) {
            return Option.empty();
        }

        var start = offset;
        var end = offset;
        // A comment that touches the operator ends it.
        while (isOperatorChar(sql, start - 1) && !sql.startsWith("*/", start - 2)) {
            start--;
        }

        while (isOperatorChar(sql, end)) {
            end++;
        }

        return Option.present(operatorName(sql.substring(start, end))).filter(name -> !SUPPORTED_OPERATORS.contains(name));
    }

    private static Map.Entry<String, Pattern> wordOperator(String name, String words) {
        return Map.entry(name, Pattern.compile("\\b" + words, Pattern.CASE_INSENSITIVE));
    }

    /// The word-written operator covering `offset` of `sql`, where a parse failed.
    private static Option<String> unsupportedWordOperator(String sql, int offset) {
        return Option.from(WORD_OPERATORS.stream()
                                         .filter(word -> covers(word.getValue(),
                                                                sql,
                                                                offset))
                                         .map(Map.Entry::getKey)
                                         .findFirst());
    }

    private static boolean covers(Pattern pattern, String sql, int offset) {
        return pattern.matcher(sql)
                      .results()
                      .anyMatch(match -> match.start() <= offset && offset < match.end());
    }

    private static String unsupportedNotice(String operator) {
        return ": operator '%s' is not supported".formatted(operator);
    }

    private static boolean isOperatorChar(String sql, int index) {
        return index >= 0
               && index < sql.length()
               && OPERATOR_CHARS.indexOf(sql.charAt(index)) >= 0;
    }

    /// The operator a run of operator characters starts with: a comment ends it, and so does a trailing sign.
    private static String operatorName(String run) {
        var name = withoutComment(withoutComment(run, "--"), "/*");

        while (name.length() > 1 && endsWithSign(name) && name.chars()
                                                              .noneMatch(c -> SIGN_KEEPING_CHARS.indexOf(c) >= 0)) {
            name = name.substring(0, name.length() - 1);
        }

        return name;
    }

    private static String withoutComment(String run, String marker) {
        var at = run.indexOf(marker);

        return at < 0
               ? run
               : run.substring(0, at);
    }

    private static boolean endsWithSign(String name) {
        return name.endsWith("+") || name.endsWith("-");
    }

    public static PostgresParser create() {
        return new PostgresParser();
    }

    public Result<CstNode> parseCst(String sql) {
        var tokens = PgSqlLexer.lex(sql);
        var result = PgSqlParser.parse(tokens);

        if (!result.isSuccess() || result.hasErrors()) {
            return new ParseError(result.diagnostics(), sql).result();
        }

        var cst = result.cst();

        return Result.success(new Converter(cst, new LineMap(sql)).convert(cst.rootIndex()));
    }

    public Result<List<CstNode>> parseScript(String sql) {
        return parseCst(sql).map(PostgresParser::extractStatements);
    }

    /// Parse failure carrying peglib's diagnostics, rendered with the `expected … at line:column`
    /// shape the previous generator produced.
    public record ParseError(List<Diagnostic> diagnostics, String input) implements Cause {
        @Override
        public String message() {
            if (diagnostics.isEmpty()) {
                return "Parse failed (no diagnostics)";
            }

            var first = diagnostics.getFirst();
            var at = new LineMap(input).locationAt(first.offset());
            var expected = first.expected() == null || first.expected().isEmpty()
                           ? first.message()
                           : "expected " + first.expected();
            var more = diagnostics.size() > 1
                       ? " (+%d more)".formatted(diagnostics.size() - 1)
                       : "";
            var unsupported = unsupportedOperator(input,
                                                  first.offset()).orElse(() -> unsupportedWordOperator(input,
                                                                                                       first.offset()))
                                                 .map(PostgresParser::unsupportedNotice)
                                                 .or("");

            return "%s at %d:%d%s%s".formatted(expected, at.line(), at.column(), more, unsupported);
        }

        public <T> Result<T> result() {
            return Result.failure(this);
        }
    }

    /// Rebuilds the facade tree from a [CstArray], re-interleaving the tokens that 0.7.x keeps
    /// outside the tree.
    private record Converter(CstArray cst, LineMap lines) {
        CstNode convert(int nodeIdx) {
            var span = spanOf(cst.spanStart(nodeIdx), cst.spanEnd(nodeIdx));

            if (cst.isError(nodeIdx)) {
                return new CstNode.Error(span,
                                         cst.textAt(nodeIdx).toString(),
                                         "");
            }

            return new CstNode.NonTerminal(span, cst.kindNameAt(nodeIdx), childrenOf(nodeIdx));
        }

        /// Child rule nodes and the tokens between them, in source order.
        private List<CstNode> childrenOf(int nodeIdx) {
            var children = new ArrayList<CstNode>();
            var tokens = cst.tokens();
            var cursor = cst.firstTokenAt(nodeIdx);
            var lastToken = cst.lastTokenAt(nodeIdx);

            for (int child = cst.firstChildAt(nodeIdx); child != CstArray.NO_NODE; child = cst.nextSiblingAt(child)) {
                appendTokens(children, tokens, cursor, cst.firstTokenAt(child) - 1);
                children.add(convert(child));
                cursor = cst.lastTokenAt(child) + 1;
            }

            appendTokens(children, tokens, cursor, lastToken);

            return List.copyOf(children);
        }

        private void appendTokens(List<CstNode> out, TokenArray tokens, int from, int to) {
            for (int t = Math.max(from, 0); t <= to && t < tokens.count(); t++) {
                if (tokens.isTrivia(t)) {
                    continue;
                }

                var span = spanOf(tokens.startAt(t), tokens.endAt(t));
                var text = tokens.textAt(t).toString();
                var kind = tokens.kindName(t);

                out.add(isInlineLiteral(kind)
                        ? new CstNode.Terminal(span, LITERAL_RULE, text)
                        : new CstNode.Token(span, kind, text));
            }
        }

        private SourceSpan spanOf(int start, int end) {
            return new SourceSpan(lines.locationAt(start), lines.locationAt(end));
        }
    }

    private static boolean isInlineLiteral(String tokenKind) {
        return tokenKind.startsWith(INLINE_PREFIX);
    }

    /// Offset → line/column, which the facade's spans carry and the token array does not.
    private record LineMap(int[] lineStarts) {
        LineMap(String input) {
            this(startsOf(input));
        }

        private static int[] startsOf(String input) {
            var starts = new ArrayList<Integer>();

            starts.add(0);
            for (int i = 0; i < input.length(); i++) {
                if (input.charAt(i) == '\n') {
                    starts.add(i + 1);
                }
            }

            return starts.stream()
                         .mapToInt(Integer::intValue)
                         .toArray();
        }

        SourceLocation locationAt(int offset) {
            var found = Arrays.binarySearch(lineStarts, offset);
            var index = found >= 0
                        ? found
                        : -found - 2;

            return new SourceLocation(index + 1, offset - lineStarts[index] + 1, offset);
        }
    }

    private static List<CstNode> extractStatements(CstNode root) {
        return switch (unwrapRoot(root)) {
            case CstNode.NonTerminal nt -> nt.children().stream().filter(child -> switch (child) {
                case CstNode.NonTerminal c -> !c.ruleName().equals("EmptyStatement");
                default -> false;
            }).toList();
            default -> List.of(root);
        };
    }

    /// peglib 0.7.x wraps the whole parse in a synthetic `_ROOT` node above the grammar's start
    /// rule; 0.6.0 handed back `Input` directly. Without unwrapping, every script reports exactly
    /// one statement — the `Input` node itself — instead of the statements inside it.
    private static CstNode unwrapRoot(CstNode node) {
        return node instanceof CstNode.NonTerminal nt && nt.ruleName()
                                                           .equals("_ROOT")
               ? nt.children()
                   .stream()
                   .filter(CstNode.NonTerminal.class::isInstance)
                   .findFirst()
                   .orElse(node)
               : node;
    }
}
