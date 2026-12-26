package org.pragmatica.jbct.parser;

import java.util.Arrays;
import java.util.List;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import org.pragmatica.lang.Option;
import org.pragmatica.peg.cst.CstArray;


/// One parsed file: its `CstArray` plus an index of the nodes by kind, so that "all nodes of kind K below node N" reads
/// only the matching nodes instead of walking everything below N (#4336).
///
/// The index lists nodes in preorder, which is document order. A subtree is a contiguous run of preorder positions, so
/// the matches below a node are a contiguous run of the kind's positions, found by two binary searches.
///
/// Built once, when the file is parsed, and never changed afterwards: safe to read from any thread. Only the cursors of
/// the file refer to it, so it is released together with them; it is deliberately in no static cache. The cost is 16 bytes
/// per node.
public final class CstTree {
    private final CstArray cst;
    /// Preorder position to node.
    private final int[] nodes;
    /// Node to preorder position.
    private final int[] positions;
    /// Node to the number of nodes in its subtree, itself included.
    private final int[] sizes;
    /// The preorder positions of all nodes, grouped by kind and ascending within a kind.
    private final int[] byKind;
    /// Kind to the start of its group in [#byKind]; one entry more than there are kinds, so a group ends where the next starts.
    private final int[] groups;

    private CstTree(CstArray cst, int[] nodes, int[] positions, int[] sizes, int[] byKind, int[] groups) {
        this.cst = cst;
        this.nodes = nodes;
        this.positions = positions;
        this.sizes = sizes;
        this.byKind = byKind;
        this.groups = groups;
    }

    static CstTree cstTree(CstArray cst) {
        var nodes = preorder(cst);
        var groups = groups(cst, nodes);

        return new CstTree(cst, nodes, positions(cst, nodes), sizes(cst, nodes), byKind(cst, nodes, groups), groups);
    }

    public CstArray cst() {
        return cst;
    }

    /// Nodes of `kind` in the subtree of `start`, `start` included, in document order.
    List<Cursor> findAll(int start, RuleKind kind) {
        var from = firstMatch(start, kind);
        var found = new Cursor[endOfMatches(start, kind) - from];

        for (int i = 0; i < found.length; i++) {
            found[i] = matchAt(from + i);
        }

        return List.of(found);
    }

    /// Nodes of any of the (distinct) `kinds` in the subtree of `start`, `start` included, in document order.
    List<Cursor> findAllOf(int start, RuleKind... kinds) {
        return Stream.of(kinds)
                     .flatMapToInt(kind -> Arrays.stream(byKind,
                                                         firstMatch(start, kind),
                                                         endOfMatches(start, kind)))
                     .sorted()
                     .mapToObj(position -> Cursor.wrap(this, nodes[position]))
                     .toList();
    }

    /// The first node of `kind` in the subtree of `start`, `start` included.
    Option<Cursor> findFirst(int start, RuleKind kind) {
        var first = firstMatch(start, kind);

        return first < endOfMatches(start, kind)
               ? Option.some(matchAt(first))
               : Option.none();
    }

    private Cursor matchAt(int slot) {
        return Cursor.wrap(this, nodes[byKind[slot]]);
    }

    private int firstMatch(int start, RuleKind kind) {
        return slot(kind, positions[start]);
    }

    private int endOfMatches(int start, RuleKind kind) {
        return slot(kind, positions[start] + sizes[start]);
    }

    /// The first slot of the kind's group in [#byKind] whose position is not below `position`. No node has the kind
    /// `UNKNOWN`, which stands for ids outside the grammar.
    private int slot(RuleKind kind, int position) {
        if (kind == RuleKind.UNKNOWN) {
            return 0;
        }

        var slot = Arrays.binarySearch(byKind, groups[kind.kindId()], groups[kind.kindId() + 1], position);

        return slot < 0
               ? -slot - 1
               : slot;
    }

    // ===== Construction =====
    private static int[] preorder(CstArray cst) {
        var root = cst.rootIndex();

        return IntStream.iterate(root, node -> node != CstArray.NO_NODE, node -> nextPreorder(cst, root, node)).toArray();
    }

    /// The node after `node` in the preorder walk of `start`'s subtree, `NO_NODE` after the last.
    static int nextPreorder(CstArray cst, int start, int node) {
        var child = cst.firstChildAt(node);

        if (child != CstArray.NO_NODE) {
            return child;
        }

        for (int current = node; current != start; current = cst.parentAt(current)) {
            var sibling = cst.nextSiblingAt(current);

            if (sibling != CstArray.NO_NODE) {
                return sibling;
            }
        }

        return CstArray.NO_NODE;
    }

    private static int[] positions(CstArray cst, int[] nodes) {
        var positions = new int[cst.nodeCount()];

        for (int position = 0; position < nodes.length; position++) {
            positions[nodes[position]] = position;
        }

        return positions;
    }

    /// Backwards through the preorder every node comes after its whole subtree, so its size is complete when it is added
    /// to the parent's.
    private static int[] sizes(CstArray cst, int[] nodes) {
        var sizes = new int[cst.nodeCount()];

        for (int position = nodes.length - 1; position > 0; position--) {
            var node = nodes[position];

            sizes[node]++;
            sizes[cst.parentAt(node)] += sizes[node];
        }

        sizes[cst.rootIndex()]++;

        return sizes;
    }

    private static int[] groups(CstArray cst, int[] nodes) {
        var groups = new int[cst.ruleTable().length + 1];

        for (var node : nodes) {
            groups[cst.kindAt(node) + 1]++;
        }

        for (int kind = 1; kind < groups.length; kind++) {
            groups[kind] += groups[kind - 1];
        }

        return groups;
    }

    private static int[] byKind(CstArray cst, int[] nodes, int[] groups) {
        var byKind = new int[nodes.length];
        var next = groups.clone();

        for (int position = 0; position < nodes.length; position++) {
            byKind[next[cst.kindAt(nodes[position])]++] = position;
        }

        return byKind;
    }
}
