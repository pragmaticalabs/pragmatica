package org.pragmatica.jbct.lint.cst;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

import org.pragmatica.jbct.lint.Diagnostic;
import org.pragmatica.jbct.lint.cst.RootResolver.Request;
import org.pragmatica.jbct.lint.cst.RootResolver.RootPlan;
import org.pragmatica.jbct.lint.cst.RunOutcome.Invocation;
import org.pragmatica.jbct.lint.cst.RunOutcome.RunResult;
import org.pragmatica.jbct.lint.cst.RunOutcome.Surface;
import org.pragmatica.jbct.parser.Java25Parser;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/// What a run hands its structure and run rules (#2528): the coverage line of every registry row, zero included; the
/// facts of each root, never another root's; the completeness of a root and the whole-root flag of a row.
class RunFactsTest {
    private static final String BUSINESS = "[lint]\nmode = \"business\"\n";
    private static final String ROOTED = BUSINESS + "[project]\nbasePackage = \"com.example\"\n";
    private static final String QUALIFIER = """
        package com.example.db;
        import org.pragmatica.aether.resource.db.SqlConnector;
        import org.pragmatica.aether.slice.annotation.ResourceQualifier;
        @ResourceQualifier(type = SqlConnector.class, config = "database.orders")
        public @interface OrdersDb {}
        """;
    private static final String QUALIFIED_SLICE = """
        package com.example.orders;
        import com.example.db.OrdersDb;
        import org.pragmatica.aether.resource.db.SqlConnector;
        import org.pragmatica.aether.slice.annotation.Slice;
        @Slice
        interface Orders {
            String find(String id);
            static Orders orders(@OrdersDb SqlConnector db) {
                var load = Load.load(db);
                return id -> load.toString();
            }
            interface Load {
                String run();
                static Load load(SqlConnector db) {
                    return () -> db.query();
                }
            }
        }
        """;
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

    /// A run rule that records what it is handed.
    private static final class Probe implements RunRule {
        final List<RootFacts> seen = new ArrayList<>();

        @Override
        public String ruleId() {
            return "JBCT-PROBE-01";
        }

        @Override
        public Stream<Diagnostic> evaluate(RootFacts root) {
            seen.add(root);
            return Stream.empty();
        }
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

    private static RunResult performed(LintRun run) {
        return run.perform(Invocation.lint(Surface.CLI))
                  .fold(cause -> fail("perform failed: " + cause.message()), result -> result);
    }

    private static RunResult probed(RootPlan plan, Probe probe, List<StructureRules.Entry> structure) {
        return performed(LintRun.lintRun(plan, new Java25Parser()::parse, List.of(probe), structure));
    }

    private static List<String> coverage(RunResult result) {
        return result.before()
                     .stream()
                     .map(RunOutcome.Line::text)
                     .filter(text -> text.contains(": judged "))
                     .toList();
    }

    private Path wholeModule() throws IOException {
        var module = module("app", ROOTED);

        source(module, "main", "com.example.register", "Register.java", REGISTER);
        source(module, "main", "com.example.checkout", "Checkout.java", CHECKOUT);
        return module;
    }

    /// C-2527-SLICE: the run collects the qualifiers its own sources declare and hands them to every file, so a slice
    /// using one of another file is read like a platform one.
    @Test
    void run_qualifierDeclaredInAnotherFile_isHonoured() throws IOException {
        var module = module("qualified", ROOTED);

        source(module, "main", "com.example.db", "OrdersDb.java", QUALIFIER);
        source(module, "main", "com.example.orders", "Orders.java", QUALIFIED_SLICE);

        var found = probed(plan(module), new Probe(), StructureRules.ALL).findings()
                                                                         .stream()
                                                                         .filter(finding -> finding.ruleId()
                                                                                                   .equals("JBCT-IO-01"))
                                                                         .toList();

        assertEquals(List.of(), found);
    }

    /// The run sees this annotation and that it is no qualifier, so the parameter is an ordinary I/O reference.
    @Test
    void run_annotationDeclaredInAnotherFileWithoutTheMarker_isAnError() throws IOException {
        var module = module("plain", ROOTED);

        source(module, "main", "com.example.db", "OrdersDb.java", "package com.example.db;\npublic @interface OrdersDb {}\n");
        source(module, "main", "com.example.orders", "Orders.java", QUALIFIED_SLICE);

        var found = probed(plan(module), new Probe(), StructureRules.ALL).findings()
                                                                         .stream()
                                                                         .filter(finding -> finding.ruleId()
                                                                                                   .equals("JBCT-IO-01"))
                                                                         .map(finding -> finding.line() + " " + finding.severity())
                                                                         .toList();

        assertEquals(List.of("8 ERROR"), found);
    }

    /// I4: every row of the registry prints its line, in registry order, whatever it judged.
    @Test
    void everyRegistryRow_printsItsLine_inRegistryOrder() throws IOException {
        var result = probed(plan(wholeModule()), new Probe(), StructureRules.ALL);

        assertEquals(StructureRules.ALL.stream()
                                       .map(rule -> rule.ruleId() + ": judged 2 of 2 file(s)")
                                       .toList(),
                     coverage(result));
    }

    /// F2: a run over two modules hands each root the facts of the files linted in THAT root.
    @Test
    void runOverTwoModules_hands_eachRootItsOwnFacts() throws IOException {
        wholeModule();
        var second = module("other", ROOTED);

        source(second, "main", "com.example.audit", "Audit.java", BARE);
        var probe = new Probe();

        probed(plan(temp), probe, StructureRules.ALL);
        assertEquals(2, probe.seen.size());
        probe.seen.forEach(root -> assertTrue(root.files()
                                                  .stream()
                                                  .allMatch(facts -> facts.sourceRoot().equals(root.sourceRoot())),
                                              () -> "" + root.files()));
        assertEquals(List.of(2, 1),
                     probe.seen.stream()
                               .sorted(Comparator.comparing(root -> -root.files().size()))
                               .map(root -> root.files().size())
                               .toList());
        assertTrue(probe.seen.stream().allMatch(RootFacts::complete));
    }

    @Test
    void facts_carryPackageAnchorsAndReferencesOfTheFile() throws IOException {
        var module = wholeModule();
        var probe = new Probe();

        probed(plan(module), probe, StructureRules.ALL);
        var files = probe.seen.getFirst().files();
        var register = files.stream().filter(facts -> facts.packageName().equals("com.example.register")).findFirst().orElseGet(() -> fail("no register"));
        var checkout = files.stream().filter(facts -> facts.packageName().equals("com.example.checkout")).findFirst().orElseGet(() -> fail("no checkout"));

        assertEquals(List.of("Register"), register.anchors().stream().map(anchor -> anchor.typeName()).toList());
        assertEquals(List.of(), checkout.anchors());
        assertEquals(List.of(List.of("com.example.register.Register")),
                     checkout.references().stream().map(TypeReference::candidates).toList());
    }

    /// Q12: a file linted alone does not make its root complete; the whole module does.
    @Test
    void oneFileLintedAlone_leavesTheRootIncomplete_theWholeModuleCompletesIt() throws IOException {
        var module = module("app", ROOTED);
        var register = source(module, "main", "com.example.register", "Register.java", REGISTER);

        source(module, "main", "com.example.checkout", "Checkout.java", CHECKOUT);
        var alone = new Probe();
        var whole = new Probe();

        probed(plan(register), alone, StructureRules.ALL);
        probed(plan(module), whole, StructureRules.ALL);
        assertEquals(2, alone.seen.getFirst().mainFiles().size());
        assertEquals(1, alone.seen.getFirst().files().size());
        assertFalse(alone.seen.getFirst().complete());
        assertTrue(whole.seen.getFirst().complete());
    }

    @Test
    void fileOfAnExcludedPackage_hasFacts_soTheRootStaysComplete() throws IOException {
        var module = module("app", ROOTED + "excludePackages = [\"com.example.checkout\"]\n");

        source(module, "main", "com.example.register", "Register.java", REGISTER);
        source(module, "main", "com.example.checkout", "Checkout.java", CHECKOUT);
        var probe = new Probe();

        probed(plan(module), probe, StructureRules.ALL);
        assertEquals(2, probe.seen.getFirst().files().size());
        assertTrue(probe.seen.getFirst().complete());
    }

    /// A row flagged `wholeRoot` judges nothing of a root the run did not lint whole, and says `0`.
    @Test
    void wholeRootRow_judgesTheCompleteRun_andNothingOfAPartialOne() throws IOException {
        var module = module("app", ROOTED);
        var register = source(module, "main", "com.example.register", "Register.java", REGISTER);

        source(module, "main", "com.example.checkout", "Checkout.java", CHECKOUT);
        var whole = List.of(StructureRules.Entry.entry("JBCT-ANC-05", true, true));

        assertEquals(List.of("JBCT-ANC-05: judged 0 of 1 file(s)"), coverage(partial(register, whole)));
        assertEquals(List.of("JBCT-ANC-05: judged 2 of 2 file(s)"), coverage(partial(module, whole)));
    }

    private static RunResult partial(Path path, List<StructureRules.Entry> structure) {
        return probed(plan(path), new Probe(), structure);
    }
}
