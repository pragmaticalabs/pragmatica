package org.pragmatica.jbct.lint.cst;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import org.pragmatica.jbct.lint.Diagnostic;
import org.pragmatica.jbct.lint.cst.RootResolver.Request;
import org.pragmatica.jbct.lint.cst.RootResolver.RootPlan;
import org.pragmatica.jbct.lint.cst.RunOutcome.Invocation;
import org.pragmatica.jbct.lint.cst.RunOutcome.Level;
import org.pragmatica.jbct.lint.cst.RunOutcome.Line;
import org.pragmatica.jbct.lint.cst.RunOutcome.Linted;
import org.pragmatica.jbct.lint.cst.RunOutcome.RunResult;
import org.pragmatica.jbct.lint.cst.RunOutcome.Surface;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.fail;

/// The per-run coverage line of every structure rule (#2526, #2528, owner 8aa96ab0a7): `<id>: judged N of M file(s)`,
/// always printed, `0 of M` included, the TREE lines in their pinned text and the ANC-05 line after them. Uses only
/// the run's public surface, so it reads the same at the commit before the registry existed.
class CoverageLinesTest {
    private static final String BUSINESS = "[lint]\nmode = \"business\"\n";
    private static final String ROOTED = BUSINESS + "[project]\nbasePackage = \"com.example\"\n";
    private static final String REGISTER = """
        package com.example.register;
        import org.pragmatica.lang.UseCase;
        @UseCase
        interface Register {
            record Request(String name) {}
            String execute(Request request);
        }
        """;
    private static final String CHECKOUT = """
        package com.example.checkout;
        import com.example.register.Register;
        class Checkout {
            Register register;
        }
        """;
    private static final String BARE = """
        package com.example.audit;
        interface Audit {
            record Request(String name) {}
            String execute(Request request);
        }
        """;

    @TempDir
    Path temp;

    private String savedUserHome;

    @BeforeEach
    void isolate() throws IOException {
        savedUserHome = System.getProperty("user.home");
        System.setProperty("user.home",
                           temp.resolve("home")
                               .toString());
        Files.createDirectories(temp.resolve(".git"));
    }

    @AfterEach
    void restore() {
        System.setProperty("user.home", savedUserHome);
    }

    private Path module(String name, String toml) throws IOException {
        var module = Files.createDirectories(temp.resolve(name));

        Files.writeString(module.resolve("pom.xml"), "<project/>\n");
        Files.writeString(module.resolve("jbct.toml"), toml);
        return module;
    }

    private static Path source(Path module, String set, String packageName, String name, String content) throws IOException {
        var directory = Files.createDirectories(module.resolve("src/" + set + "/java/" + packageName.replace('.', '/')));

        return Files.writeString(directory.resolve(name), content);
    }

    private static RootPlan plan(Path... paths) {
        return RootResolver.resolve(Request.request(List.of(paths)))
                           .fold(cause -> fail("resolve failed: " + cause.message()), plan -> plan);
    }

    private static RunResult linted(RootPlan plan) {
        return LintRun.lintRun(plan)
                      .perform(Invocation.lint(Surface.CLI))
                      .fold(cause -> fail("perform failed: " + cause.message()), result -> result);
    }

    private static List<String> coverage(RunResult result) {
        return result.before()
                     .stream()
                     .filter(line -> line.level() == Level.INFO)
                     .map(Line::text)
                     .filter(text -> text.contains(": judged "))
                     .toList();
    }

    private Path wholeModule() throws IOException {
        var module = module("app", ROOTED);

        source(module, "main", "com.example.register", "Register.java", REGISTER);
        source(module, "main", "com.example.checkout", "Checkout.java", CHECKOUT);
        return module;
    }

    /// I4: every row of the registry prints its line, in registry order, whatever it judged.
    @Test
    void everyStructureRule_printsItsLine_inOrder() throws IOException {
        var result = linted(plan(wholeModule()));

        assertEquals(List.of("JBCT-TREE-01: judged 2 of 2 file(s)",
                             "JBCT-TREE-02: judged 2 of 2 file(s)",
                             "JBCT-ANC-05: judged 2 of 2 file(s)",
                             "JBCT-IO-01: judged 2 of 2 file(s)",
                             "JBCT-IO-02: judged 2 of 2 file(s)",
                             "JBCT-IO-03: judged 2 of 2 file(s)",
                             "JBCT-IO-04: judged 2 of 2 file(s)"),
                     coverage(result));
    }

    @Test
    void ruleSetOff_printsZero_forThatRowOnly() throws IOException {
        var module = module("off", ROOTED + "[lint.rules]\nJBCT-ANC-05 = \"off\"\n");

        source(module, "main", "com.example.register", "Register.java", REGISTER);
        source(module, "main", "com.example.checkout", "Checkout.java", CHECKOUT);
        assertEquals(List.of("JBCT-TREE-01: judged 2 of 2 file(s)",
                             "JBCT-TREE-02: judged 2 of 2 file(s)",
                             "JBCT-ANC-05: judged 0 of 2 file(s)",
                             "JBCT-IO-01: judged 2 of 2 file(s)",
                             "JBCT-IO-02: judged 2 of 2 file(s)",
                             "JBCT-IO-03: judged 2 of 2 file(s)",
                             "JBCT-IO-04: judged 2 of 2 file(s)"),
                     coverage(linted(plan(module))));
    }

    @Test
    void testRoot_printsZero_forEveryRow() throws IOException {
        var module = module("tests", ROOTED);

        source(module, "test", "com.example.register", "RegisterTest.java", CHECKOUT);
        assertEquals(List.of("JBCT-TREE-01: judged 0 of 1 file(s)",
                             "JBCT-TREE-02: judged 0 of 1 file(s)",
                             "JBCT-ANC-05: judged 0 of 1 file(s)",
                             "JBCT-IO-01: judged 0 of 1 file(s)",
                             "JBCT-IO-02: judged 0 of 1 file(s)",
                             "JBCT-IO-03: judged 0 of 1 file(s)",
                             "JBCT-IO-04: judged 0 of 1 file(s)"),
                     coverage(linted(plan(module.resolve("src/test/java")))));
    }

    @Test
    void unanchoredUseCaseShape_isFlaggedByTheRun_atWarning() throws IOException {
        var module = wholeModule();

        source(module, "main", "com.example.audit", "Audit.java", BARE);
        var found = linted(plan(module)).files()
                                        .stream()
                                        .flatMap(file -> file.lint() instanceof Linted(var diagnostics)
                                                         ? diagnostics.stream()
                                                         : Stream.<Diagnostic> empty())
                                        .filter(diagnostic -> diagnostic.ruleId().equals("JBCT-ANC-05"))
                                        .toList();

        assertEquals(1, found.size());
        assertEquals(2, found.getFirst().line());
    }
}
