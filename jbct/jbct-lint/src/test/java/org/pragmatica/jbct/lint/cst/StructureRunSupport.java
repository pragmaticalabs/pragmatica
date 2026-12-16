package org.pragmatica.jbct.lint.cst;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import org.pragmatica.jbct.lint.Diagnostic;
import org.pragmatica.jbct.lint.cst.RootResolver.Request;
import org.pragmatica.jbct.lint.cst.RootResolver.RootPlan;
import org.pragmatica.jbct.lint.cst.RunOutcome.Invocation;
import org.pragmatica.jbct.lint.cst.RunOutcome.RunResult;
import org.pragmatica.jbct.lint.cst.RunOutcome.Surface;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.fail;

/// Shared harness of the run-rule tests (#2528): a business module with `basePackage = app` in an isolated `@TempDir`,
/// source builders for the shapes the book stages use, and the findings of a real [LintRun] over it.
abstract class StructureRunSupport {
    static final String BUSINESS = "[lint]\nmode = \"business\"\n";
    static final String ROOTED = BUSINESS + "[project]\nbasePackage = \"app\"\n";
    private static final String SLICE_IMPORT = "import org.pragmatica.aether.slice.annotation.Slice;";
    private static final String USE_CASE_IMPORT = "import org.pragmatica.lang.UseCase;";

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

    private int modules;

    /// A fresh business module of the test, one directory per call.
    Path module(String toml) throws IOException {
        var module = Files.createDirectories(temp.resolve("app" + modules++));

        Files.writeString(module.resolve("pom.xml"), "<project/>\n");
        Files.writeString(module.resolve("jbct.toml"), toml);
        return module;
    }

    static Path source(Path module, String set, String packageName, String name, String content) throws IOException {
        var directory = Files.createDirectories(module.resolve("src/" + set + "/java/" + packageName.replace('.', '/')));

        return Files.writeString(directory.resolve(name + ".java"), content);
    }

    /// A single-method `@UseCase` in `packageName`; `body` lines are added to the interface.
    static String useCase(String packageName, String name, String... body) {
        return "package " + packageName + ";\n\n" + USE_CASE_IMPORT + "\n\n@UseCase\ninterface " + name + " {\n"
               + "    String execute(String in);\n" + String.join("\n", body) + "\n}\n";
    }

    /// A `@Slice` with `methods` abstract methods.
    static String slice(String packageName, String name, int methods) {
        var declared = Stream.iterate(0, index -> index + 1)
                             .limit(methods)
                             .map(index -> "    String run" + index + "(String in);")
                             .toList();

        return "package " + packageName + ";\n\n" + SLICE_IMPORT + "\n\n@Slice\ninterface " + name + " {\n"
               + String.join("\n", declared) + "\n}\n";
    }

    static String record(String packageName, String name) {
        return "package " + packageName + ";\n\nrecord " + name + "(String value) {}\n";
    }

    static String plain(String packageName, String name) {
        return "package " + packageName + ";\n\nclass " + name + " {}\n";
    }

    /// Writes `package -> (name -> content)` under the module's main root.
    static void write(Path module, Map<String, String> files) throws IOException {
        for (var entry : files.entrySet()) {
            var key = entry.getKey();
            var dot = key.lastIndexOf('.');

            source(module, "main", key.substring(0, dot), key.substring(dot + 1), entry.getValue());
        }
    }

    /// The three book stages as `package.Type -> source`: flat use-case packages, a composing use case with children,
    /// subsystems of use cases.
    static Map<String, String> flat() {
        return files("app.holdseat.HoldSeat", useCase("app.holdseat", "HoldSeat"),
                     "app.holdseat.HoldSeatRequest", record("app.holdseat", "HoldSeatRequest"),
                     "app.holdseat.steps.LoadSeat", plain("app.holdseat.steps", "LoadSeat"),
                     "app.holdseat.io.JooqSeats", plain("app.holdseat.io", "JooqSeats"),
                     "app.pay.Pay", useCase("app.pay", "Pay"),
                     "app.shared.Money", record("app.shared", "Money"));
    }

    static Map<String, String> composing() {
        return files("app.booking.Booking", useCase("app.booking", "Booking"),
                     "app.booking.holdseat.HoldSeat", useCase("app.booking.holdseat", "HoldSeat"),
                     "app.booking.pay.Pay", useCase("app.booking.pay", "Pay"),
                     "app.booking.shared.Money", record("app.booking.shared", "Money"),
                     "app.booking.holdseat.io.JooqSeats", plain("app.booking.holdseat.io", "JooqSeats"));
    }

    static Map<String, String> subsystems() {
        return files("app.reservations.holdseat.HoldSeat", useCase("app.reservations.holdseat", "HoldSeat"),
                     "app.reservations.pay.Pay", useCase("app.reservations.pay", "Pay"),
                     "app.billing.invoice.Invoice", useCase("app.billing.invoice", "Invoice"),
                     "app.billing.refund.Refund", useCase("app.billing.refund", "Refund"),
                     "app.billing.shared.Money", record("app.billing.shared", "Money"),
                     "app.shared.Ids", record("app.shared", "Ids"));
    }

    static Map<String, String> files(String... keyAndSource) {
        var files = new LinkedHashMap<String, String>();

        for (var index = 0; index < keyAndSource.length; index += 2) {
            files.put(keyAndSource[index], keyAndSource[index + 1]);
        }

        return files;
    }

    static Map<String, String> plus(Map<String, String> base, String... keyAndSource) {
        var files = new LinkedHashMap<>(base);

        files.putAll(files(keyAndSource));
        return files;
    }

    static RootPlan plan(Path... paths) {
        return RootResolver.resolve(Request.request(List.of(paths)))
                           .fold(cause -> fail("resolve failed: " + cause.message()), plan -> plan);
    }

    static RunResult linted(Path... paths) {
        return LintRun.lintRun(plan(paths))
                      .perform(Invocation.lint(Surface.CLI))
                      .fold(cause -> fail("perform failed: " + cause.message()), result -> result);
    }

    /// The run findings of the rules whose ID starts with `prefix`, as `ruleId:File.java`, sorted.
    static List<String> found(RunResult result, String prefix) {
        return findings(result, prefix).map(diagnostic -> diagnostic.ruleId() + ":" + diagnostic.file())
                                       .sorted()
                                       .toList();
    }

    static Stream<Diagnostic> findings(RunResult result, String prefix) {
        return result.findings()
                     .stream()
                     .filter(diagnostic -> diagnostic.ruleId().startsWith(prefix));
    }

    static List<String> coverage(RunResult result) {
        return result.before()
                     .stream()
                     .map(RunOutcome.Line::text)
                     .filter(text -> text.contains(": judged "))
                     .toList();
    }
}
