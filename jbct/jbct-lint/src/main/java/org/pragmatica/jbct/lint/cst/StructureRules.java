package org.pragmatica.jbct.lint.cst;

import java.util.List;


/// The one registry of structure rules (#2526, #2528): the rules that judge the layout of business code. The run prints
/// one coverage line per entry, `<id>: judged N of M file(s)`, always, `0 of M` included (owner 8aa96ab0a7), and a root
/// is asked for its base package when it runs an entry that reads it ([TreeRoot]).
///
/// A new structure rule is one row here, in the order its coverage line prints; the run's printing logic does not change.
sealed interface StructureRules permits StructureRules.unused {
    record unused() implements StructureRules {}

    /// One structure rule: `readsBasePackage` when it can judge only a root the run gave a package tree (a main root with a
    /// usable `[project] basePackage`), so test roots and refused roots are never judged by it; `wholeRoot` when its
    /// verdict reads the files of the whole root (not one file), so it judges nothing, and its line says `0`, unless
    /// the run linted every main file of the root ([RootFacts#complete]).
    record Entry(String ruleId, boolean readsBasePackage, boolean wholeRoot) {
        static Entry entry(String ruleId, boolean readsBasePackage, boolean wholeRoot) {
            return new Entry(ruleId, readsBasePackage, wholeRoot);
        }
    }

    List<Entry> ALL = List.of(Entry.entry("JBCT-TREE-01", true, false),
                              Entry.entry("JBCT-TREE-02", true, false),
                              Entry.entry("JBCT-ANC-05", true, false),
                              Entry.entry("JBCT-IO-01", true, false),
                              Entry.entry("JBCT-IO-02", true, false),
                              Entry.entry("JBCT-IO-03", true, false),
                              Entry.entry("JBCT-IO-04", true, false));

    /// The ids of the rules that read a root's base package, in registry order.
    static List<String> baseReaders() {
        return ALL.stream()
                  .filter(Entry::readsBasePackage)
                  .map(Entry::ruleId)
                  .toList();
    }
}
