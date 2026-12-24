package org.pragmatica.jbct.parser;

import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.pragmatica.jbct.parser.v6.Java25Lexer;
import org.pragmatica.jbct.parser.v6.Java25ParserV6;
import org.pragmatica.lang.Result;
import org.pragmatica.peg.cst.CstArray;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;


/// Pins the kind index of [CstTree]: for every node of a file and every kind, the lookups below the node return exactly
/// the nodes a plain recursive walk finds, in the same order (#4336). For every node it also pins the child list against
/// the stream of children.
class CstTreeTest {
    private static final String NESTED = """
    package p;

    class Outer {
        int before() { return 1; }

        class Inner {
            void run() {
                record Local(int x) { int twice() { return x * 2; } }

                Runnable r = new Runnable() {
                    public void run() { Supplier<Integer> s = () -> { return new Local(1).twice(); }; }
                };
            }
        }

        interface Shape { double area(); default String label() { return "shape"; } }

        record Pair(String left, int right) {
            static Pair pair(String left) { return new Pair(left, 0); }
        }

        enum Color {
            RED { String hex() { return "f00"; } },
            GREEN { String hex() { return "0f0"; } };

            abstract String hex();
        }

        int after() { return 2; }
    }
    """;

    @ParameterizedTest
    @ValueSource(strings = {"src/main/java/org/pragmatica/jbct/parser/CstNodes.java", "src/main/java/org/pragmatica/jbct/parser/Cursor.java", "src/main/java/org/pragmatica/jbct/parser/Java25Parser.java", "src/main/java/org/pragmatica/jbct/parser/LineIndex.java", "src/main/java/org/pragmatica/jbct/parser/RuleKind.java", "src/main/java/org/pragmatica/jbct/parser/TriviaToken.java", "../jbct-lint/src/main/java/org/pragmatica/jbct/lint/cst/LintRun.java", "../jbct-lint/src/main/java/org/pragmatica/jbct/lint/cst/rules/MapperSafety.java", "../jbct-format/src/main/java/org/pragmatica/jbct/format/flow/FlowPrinter.java", "../jbct-format/src/test/resources/format-examples/Annotations.java", "../jbct-format/src/test/resources/format-examples/Enums.java", "../jbct-format/src/test/resources/format-examples/Records.java", "../jbct-format/src/test/resources/format-examples/SwitchExpressions.java"})
    void lookups_matchPlainWalk_inRealFiles(String file) {
        var root = parse(Result.lift(() -> Files.readString(Path.of(file))).unwrap());

        assertThat(mismatches(root)).isEmpty();
        assertThat(kindsBelow(root)).hasSizeGreaterThan(20);
    }

    @Test
    void lookups_matchPlainWalk_inNestedLocalAndAnonymousTypes() {
        var root = parse(NESTED);

        assertThat(mismatches(root)).isEmpty();
        assertThat(kindsBelow(root)).contains(RuleKind.CLASS_DECL,
                                              RuleKind.LOCAL_TYPE_DECL,
                                              RuleKind.INTERFACE_MEMBER,
                                              RuleKind.RECORD_MEMBER,
                                              RuleKind.ENUM_CONST,
                                              RuleKind.LAMBDA,
                                              RuleKind.METHOD_DECL);
        assertThat(CstNodes.findAllMethods(root)).hasSize(11);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "// only a comment\n", "package p;\n"})
    void lookups_matchPlainWalk_inSourcesWithoutTypes(String source) {
        assertThat(mismatches(recovered(source))).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"class A { void a() { int = ; } void b() { } }", "class A { } ) ) class B { int x; }"})
    void lookups_matchPlainWalk_inSourcesWithSyntaxErrors(String source) {
        var root = recovered(source);

        assertThat(CstNodes.findAll(root, node -> node instanceof Cursor.ErrorNode)).isNotEmpty();
        assertThat(mismatches(root)).isEmpty();
    }

    @Test
    void childLists_refuseChanges() {
        var branches = CstNodes.findAll(parse(NESTED), node -> node instanceof Cursor.Branch);

        assertThat(branches.stream().map(node -> CstNodes.children(node).size())).contains(1, 2, 3);
        assertThat(branches).allSatisfy(node -> {
            var children = CstNodes.children(node);

            assertThatThrownBy(() -> children.add(node)).isInstanceOf(UnsupportedOperationException.class);
            assertThatThrownBy(() -> children.set(0, node)).isInstanceOf(UnsupportedOperationException.class);
            assertThatThrownBy(() -> children.remove(0)).isInstanceOf(UnsupportedOperationException.class);
        });
    }

    @Test
    void parses_shareNoTree() {
        var first = parse(NESTED);
        var second = parse(NESTED);

        assertThat(first.tree()).isNotSameAs(second.tree());
        assertThat(CstNodes.findAll(first, RuleKind.METHOD_DECL)).allMatch(node -> node.tree() == first.tree());
        assertThat(CstNodes.findAll(second, RuleKind.METHOD_DECL)).allMatch(node -> node.tree() == second.tree());
    }

    @Test
    void fields_areAllFinalAndNoneStatic() {
        var fields = Stream.of(CstTree.class.getDeclaredFields()).filter(field -> !field.isSynthetic()).toList();

        assertThat(fields).isNotEmpty()
                  .allMatch(field -> Modifier.isFinal(field.getModifiers()))
                  .noneMatch(field -> Modifier.isStatic(field.getModifiers()));
    }

    /// Every lookup below every node that differs from the plain walk. A list rather than an assertion per lookup: a large
    /// file needs millions of them.
    private static List<String> mismatches(Cursor root) {
        var mismatches = new ArrayList<String>();

        for (int start : plainWalk(root.cst(), root.idx())) {
            var node = Cursor.wrap(root.tree(), start);
            var expected = byKind(node);

            for (var kind : RuleKind.values()) {
                var wanted = expected.getOrDefault(kind, List.of());

                if (!indexes(CstNodes.findAll(node, kind)).equals(wanted)) {
                    mismatches.add("findAll " + kind + " below " + start);
                }

                if (!indexes(CstNodes.findFirst(node, kind).stream().toList()).equals(wanted.stream().limit(1).toList())) {
                    mismatches.add("findFirst " + kind + " below " + start);
                }
            }

            var children = streamedChildren(node);
            var childKinds = children.stream().map(Cursor::kindId).collect(Collectors.toSet());

            if (!childList(node).equals(children)) {
                mismatches.add("childList of " + start);
            }

            if (!CstNodes.children(node).equals(children)) {
                mismatches.add("children of " + start);
            }

            for (var kind : RuleKind.values()) {
                if (CstNodes.hasChildOfRule(node, kind) != childKinds.contains(kind.kindId())) {
                    mismatches.add("hasChildOfRule " + kind + " of " + start);
                }
            }

            if (!indexes(CstNodes.findAllMethods(node)).equals(plainMethods(node))) {
                mismatches.add("findAllMethods below " + start);
            }
        }

        return mismatches;
    }

    private static List<Cursor> childList(Cursor node) {
        return node instanceof Cursor.Branch branch
               ? branch.childList()
               : List.of();
    }

    private static List<Cursor> streamedChildren(Cursor node) {
        return node instanceof Cursor.Branch branch
               ? branch.children().toList()
               : List.of();
    }

    private static Map<RuleKind, List<Integer>> byKind(Cursor start) {
        var cst = start.cst();
        var nodes = new EnumMap<RuleKind, List<Integer>>(RuleKind.class);

        for (int node : plainWalk(cst, start.idx())) {
            nodes.computeIfAbsent(RuleKind.ruleKind(cst.kindAt(node)),
                                  _ -> new ArrayList<>()).add(node);
        }

        return nodes;
    }

    private static Set<RuleKind> kindsBelow(Cursor root) {
        var kinds = EnumSet.noneOf(RuleKind.class);

        kinds.addAll(byKind(root).keySet());

        return kinds;
    }

    private static List<Integer> plainMethods(Cursor start) {
        return plainWalk(start.cst(),
                         start.idx()).stream()
                        .filter(node -> CstNodes.isMethodMember(Cursor.wrap(start.tree(),
                                                                            node)))
                        .toList();
    }

    private static List<Integer> plainWalk(CstArray cst, int start) {
        var nodes = new ArrayList<Integer>();

        collect(cst, start, nodes);

        return nodes;
    }

    private static void collect(CstArray cst, int node, List<Integer> into) {
        into.add(node);
        for (int child = cst.firstChildAt(node); child != CstArray.NO_NODE; child = cst.nextSiblingAt(child)) {
            collect(cst, child, into);
        }
    }

    private static List<Integer> indexes(List<Cursor> nodes) {
        return nodes.stream()
                    .map(Cursor::idx)
                    .toList();
    }

    private static Cursor parse(String source) {
        return new Java25Parser().parse(source)
                                 .unwrap();
    }

    /// The tree with its error nodes, which [Java25Parser] refuses to return.
    private static Cursor recovered(String source) {
        return Cursor.root(Java25ParserV6.parse(Java25Lexer.lex(source)).cst());
    }
}
