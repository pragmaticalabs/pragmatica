package org.pragmatica.jbct.parser;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.pragmatica.lang.Option;
import org.pragmatica.peg.cst.CstArray;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;


/// Pins the contract of [CstNodes#stream] / [CstNodes#findAll] and [CstNodes#findAncestorPath]
/// against plain recursive child/sibling searches kept here (#4336).
class CstNodesTraversalTest {
    private static final String CLASS_FIXTURE = """
    package p;

    import java.util.List;

    public class Outer {
        private static final int LIMIT = 3;

        List<String> names(List<String> all) {
            return all.stream().filter(n -> !n.isEmpty()).map(n -> n.trim()).toList();
        }

        static class Inner {
            void run() {
                Runnable r = () -> { int x = LIMIT; };
            }
        }

        record Pair(String left, int right) {
            static Pair pair(String left, int right) {
                return new Pair(left, right);
            }
        }
    }
    """;
    private static final String INTERFACE_FIXTURE = """
    public interface Shape {
        double area();

        default String label() {
            return "shape";
        }

        enum Kind {
            ROUND, SQUARE;

            boolean round() {
                return this == ROUND;
            }
        }

        record Circle(double radius) implements Shape {
            public double area() {
                return 3.14 * radius * radius;
            }
        }
    }
    """;
    private static final String RECORD_FIXTURE = """
    record Box<T>(T value) {
        <R> Box<R> map(java.util.function.Function<T, R> mapper) {
            return new Box<>(mapper.apply(value));
        }

        interface Visitor {
            void visit(Box<?> box);
        }
    }
    """;
    private static final String ENUM_FIXTURE = """
    enum Color {
        RED {
            String hex() { return "f00"; }
        },
        GREEN {
            String hex() { return "0f0"; }
        };

        abstract String hex();

        class Holder {
            java.util.function.Supplier<String> supplier = () -> RED.hex();
        }
    }
    """;

    @ParameterizedTest
    @ValueSource(strings = {CLASS_FIXTURE, INTERFACE_FIXTURE, RECORD_FIXTURE, ENUM_FIXTURE})
    void stream_yieldsPreorderWithRootFirst_forEveryStartNode(String source) {
        var root = parse(source);

        for (var start : preorder(root)) {
            var expected = indexes(preorder(start));

            assertThat(indexes(CstNodes.stream(start).toList())).isEqualTo(expected);
            assertThat(indexes(CstNodes.findAll(start, _ -> true))).isEqualTo(expected);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {CLASS_FIXTURE, INTERFACE_FIXTURE, RECORD_FIXTURE, ENUM_FIXTURE})
    void stream_stopsAtTheFirstMatch(String source) {
        var root = parse(source);
        var all = preorder(root);
        var wanted = all.get(all.size() / 3).idx();
        var seen = new AtomicInteger();

        CstNodes.stream(root)
                .peek(_ -> seen.incrementAndGet())
                .filter(node -> node.idx() == wanted)
                .findFirst();

        assertThat(seen.get()).isEqualTo(all.size() / 3 + 1);
    }

    @ParameterizedTest
    @ValueSource(strings = {CLASS_FIXTURE, INTERFACE_FIXTURE, RECORD_FIXTURE, ENUM_FIXTURE})
    void findAncestorPath_matchesPlainSearch_forTrueRoot(String source) {
        var root = parse(source);

        for (var target : preorder(root)) {
            assertThat(pathIndexes(root, target)).isEqualTo(plainPath(root, target));
            assertThat(pathIndexes(root, target).isPresent()).isTrue();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {CLASS_FIXTURE, INTERFACE_FIXTURE, RECORD_FIXTURE, ENUM_FIXTURE})
    void findAncestorPath_matchesPlainSearch_forNestedTypeAsRoot(String source) {
        var root = parse(source);
        var nested = nestedType(root);
        var inside = 0;
        var outside = 0;

        for (var target : preorder(root)) {
            var expected = plainPath(nested, target);

            assertThat(pathIndexes(nested, target)).isEqualTo(expected);

            if (expected.isPresent()) {
                inside++;
            } else {
                outside++;
            }
        }

        assertThat(inside).isGreaterThan(1);
        assertThat(outside).isGreaterThan(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {CLASS_FIXTURE, INTERFACE_FIXTURE, RECORD_FIXTURE, ENUM_FIXTURE})
    void findAncestorPath_isNone_forTargetFromAnotherTree(String source) {
        var root = parse(source);
        var other = parse(source);

        for (var target : preorder(other)) {
            assertThat(CstNodes.findAncestorPath(root, target).isPresent()).isFalse();
        }
    }

    private static Cursor parse(String source) {
        return new Java25Parser().parse(source)
                               .unwrap();
    }

    /// The first type declaration strictly inside the outermost one.
    private static Cursor nestedType(Cursor root) {
        return preorder(root).stream()
                       .filter(node -> CstNodes.tokenText(node)
                                               .matches("(static)?(class|record|enum|interface)(Inner|Kind|Visitor|Holder)\\b.*"))
                       .findFirst()
                       .orElseThrow();
    }

    private static List<Cursor> preorder(Cursor start) {
        var nodes = new ArrayList<Cursor>();

        collect(start.tree(), start.idx(), nodes);

        return nodes;
    }

    private static void collect(CstTree tree, int idx, List<Cursor> into) {
        var cst = tree.cst();

        into.add(Cursor.wrap(tree, idx));

        for (int child = cst.firstChildAt(idx); child != CstArray.NO_NODE; child = cst.nextSiblingAt(child)) {
            collect(tree, child, into);
        }
    }

    private static List<Integer> indexes(List<Cursor> nodes) {
        return nodes.stream()
                    .map(Cursor::idx)
                    .toList();
    }

    private static Option<List<Integer>> pathIndexes(Cursor root, Cursor target) {
        return CstNodes.findAncestorPath(root, target)
                       .map(CstNodesTraversalTest::indexes);
    }

    private static Option<List<Integer>> plainPath(Cursor root, Cursor target) {
        var path = new ArrayList<Integer>();

        return plainSearch(root.cst(), root.idx(), target.idx(), path)
               ? Option.some(path)
               : Option.none();
    }

    private static boolean plainSearch(CstArray cst, int current, int target, List<Integer> path) {
        path.add(current);

        if (current == target) {
            return true;
        }

        for (int child = cst.firstChildAt(current); child != CstArray.NO_NODE; child = cst.nextSiblingAt(child)) {
            if (plainSearch(cst, child, target, path)) {
                return true;
            }
        }

        path.removeLast();

        return false;
    }
}
