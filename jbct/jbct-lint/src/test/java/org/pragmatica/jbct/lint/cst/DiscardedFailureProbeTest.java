package org.pragmatica.jbct.lint.cst;

import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.pragmatica.jbct.lint.Diagnostic;
import org.pragmatica.jbct.lint.LintContext;
import org.pragmatica.jbct.lint.cst.rules.CstDiscardedResultRule;
import org.pragmatica.jbct.lint.cst.rules.CstDiscardedResultRule.Options;
import org.pragmatica.jbct.lint.cst.rules.CstUnreadAllOfRule;
import org.pragmatica.jbct.shared.SourceFile;

import static org.junit.jupiter.api.Assertions.*;

/// The probes of #4548: what each option finds, and that the registered rule does not change.
class DiscardedFailureProbeTest {
    private static final Set<String> NAMES = Set.of("drain", "publish", "mapToUnit", "onSuccess", "onFailure");

    private static List<Diagnostic> lint(boolean underContract, String members) {
        return lint(List.of(new CstDiscardedResultRule(Options.options(true, NAMES, underContract)),
                            new CstUnreadAllOfRule(underContract)),
                    members);
    }

    private static List<Diagnostic> lint(List<CstLintRule> rules, String members) {
        var source = SourceFile.sourceFile(Path.of("Test.java"), "package org.example;\nclass Foo {\n" + members + "\n}\n");

        return CstLinter.cstLinter(LintContext.defaultContext(), rules)
                        .lint(source)
                        .onFailure(cause -> fail("Parse failed: " + cause.message()))
                        .or(List.of());
    }

    private static List<Diagnostic> lintBody(String body) {
        return lint(false, "void run() {\n" + body + "\n}");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "node.drain(id);",
            "drain(id);",
            "node.drain(a(b(1)), \")\", ')');",
            "if (ready) node.drain(id);",
            "client.call(x).onSuccess(v -> store(v.id()));",
            "client.call(x).onFailure(c -> log(c)).flatMap(v -> next(v)).onSuccess(v -> store(v));",
            "other(); // FER: about the other call\n node.drain(id);",
            "// FER:\n node.drain(id);",
            "run(() -> { node.drain(id); });",
            "client.call(x).onSuccess(v -> {\n // FER: inner\n other(v); });"
    })
    void byBracket_droppedFailure_oneFinding(String body) {
        var found = lintBody(body);

        assertEquals(1, found.size(), () -> body + " " + found);
        assertEquals("JBCT-RET-07", found.getFirst().ruleId());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "list.add(id);",
            "var done = node.drain(id);",
            "done = node.drain(id);",
            "return node.drain(id);",
            "node.drain(id).close();",
            "client.call(x).onSuccess(v -> store(v)).onFailure(c -> log(c.message()));",
            "client.call(x).onFailure(c -> log(c)).onSuccess(v -> store(v));",
            "// FER: the next sweep repeats it\n node.drain(id);",
            "node.drain(id); // FER: the next sweep repeats it",
            "client.call(x)\n // FER: the next sweep repeats it\n .onSuccess(v -> store(v));",
            "log(\"node.drain(id);\");"
    })
    void byBracket_keptOrExplained_noFinding(String body) {
        assertEquals(List.of(), lintBody(body));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "return Promise.allOf(all(x)).mapToUnit();",
            "return Promise.allOf(all).map(_ -> unit());",
            "return Promise.allOf(all).flatMap(_ -> next());",
            "return Promise.allOf(all)\n .timeout(limit(1))\n .mapToUnit();",
            "return run(() -> Promise.allOf(all).mapToUnit());"
    })
    void allOf_reducedUnread_oneFinding(String body) {
        var found = lintBody(body);

        assertEquals(1, found.size(), () -> body + " " + found);
        assertEquals("JBCT-RET-09", found.getFirst().ruleId());
        assertEquals(4, found.getFirst().line());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "return Result.allOf(all).mapToUnit();",
            "return Promise.allOf(all).flatMap(r -> Result.allOf(r).async()).mapToUnit();",
            "return Promise.allOf(all).map(Result::allOf).mapToUnit();",
            "return Promise.allOf(all);",
            "// FER: each member logs its own failure\n return Promise.allOf(all).mapToUnit();"
    })
    void allOf_readOrExplained_noFinding(String body) {
        assertEquals(List.of(), lintBody(body));
    }

    @Test
    void contract_hidesBothRulesUntilTheOptionIsOn() {
        var members = "@Contract void run() { node.drain(id); }\n"
                      + "@Contract Promise<Unit> all() { return Promise.allOf(all).mapToUnit(); }";

        assertEquals(List.of(), lint(false, members));
        assertEquals(List.of("JBCT-RET-07", "JBCT-RET-09"),
                     lint(true, members).stream().map(Diagnostic::ruleId).toList());
    }

    @Test
    void suppressWarnings_stillAppliesUnderTheContractOption() {
        assertEquals(List.of(),
                     lint(true, "@SuppressWarnings(\"JBCT-RET-07\") @Contract void run() { node.drain(id); }"));
        assertEquals(List.of(), lint(true, "@SuppressWarnings(\"all\") void run() { node.drain(id); }"));
    }

    @Test
    void registeredRules_doNotChange() {
        var members = "void run() { node.drain(id); client.call(x).onSuccess(v -> store(v.id())); }\n"
                      + "Promise<Unit> all() { return Promise.allOf(all).mapToUnit(); }";
        var ids = CstLinter.fileRules(CstLinter.rulesFor(LintContext.defaultContext().mode()));

        assertTrue(lint(ids, members).stream()
                                     .noneMatch(d -> Set.of("JBCT-RET-07", "JBCT-RET-09").contains(d.ruleId())));
    }
}
