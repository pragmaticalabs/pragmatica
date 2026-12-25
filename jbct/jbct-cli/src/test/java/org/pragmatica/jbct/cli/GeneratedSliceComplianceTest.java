package org.pragmatica.jbct.cli;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import org.pragmatica.jbct.config.ConfigLoader;
import org.pragmatica.jbct.config.JbctConfig;
import org.pragmatica.jbct.format.flow.FlowFormatter;
import org.pragmatica.jbct.init.EventAdder;
import org.pragmatica.jbct.init.PersistenceAdder;
import org.pragmatica.jbct.init.SliceAdder;
import org.pragmatica.jbct.init.SliceProjectInitializer;
import org.pragmatica.jbct.lint.Diagnostic;
import org.pragmatica.jbct.lint.DiagnosticSeverity;
import org.pragmatica.jbct.lint.LintContext;
import org.pragmatica.jbct.lint.cst.CstLinter;
import org.pragmatica.jbct.shared.SourceFile;
import org.pragmatica.lang.Option;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;


/// Structural drift gate for the `jbct init` scaffold (issue #511).
///
/// The scaffold's own `pom.xml` binds `jbct:format-check` + `jbct:lint` to the build, so the very
/// first `./run-forge.sh` a cold user runs will FAIL if the generated sources drift from the current
/// formatter/linter. This test runs `jbct init` into a temp dir and drives the generated Java through
/// the SAME rc3 [FlowFormatter#isFormatted] and [CstLinter#lint] the build gate uses — so any future
/// template↔tool drift breaks this fast test instead of the cold user. It is the same one-source-of-
/// truth doctrine as the codec-registry and retry-divergence gates.
///
/// Kept fast + hermetic (no Maven, no network): the heavy `run-forge.sh → hello` leg lives in
/// `aether/forge/forge-tests` (GeneratedSliceForgeE2ETest).
class GeneratedSliceComplianceTest {
    private static final String VERSION = "1.0.0-rc5";

    @TempDir
    Path tempDir;

    @Test
    void generatedSources_currentFormatter_reportNoFormatDrift() {
        var files = generateScaffold();

        for (var file : allJavaSources(files)) {
            assertThat(isFormatted(file))
                      .as("format-check must pass on generated %s (run 'mvn jbct:format' after editing templates)",
                          file.getFileName())
                      .isTrue();
        }
    }

    @Test
    void generatedMainSources_currentLinter_reportNoLintErrors() {
        var files = generateScaffold();

        for (var file : mainJavaSources(files)) {
            assertThat(lintDiagnostics(file, DiagnosticSeverity.ERROR))
                      .as("generated main source %s must have no lint errors", file.getFileName())
                      .isEmpty();
        }
    }

    @Test
    void generatedSliceInterface_currentLinter_isFullyCompliant() {
        var files = generateScaffold();
        var slice = mainJavaSources(files).stream()
                                          .filter(p -> p.getFileName().toString().equals("HelloWorld.java"))
                                          .findFirst()
                                          .orElseThrow();

        assertThat(lintDiagnostics(slice, DiagnosticSeverity.ERROR))
                  .as("scaffold slice interface must have zero lint errors")
                  .isEmpty();
        assertThat(lintDiagnostics(slice, DiagnosticSeverity.WARNING))
                  .as("scaffold slice interface is the JBCT exemplar and must have zero lint warnings")
                  .isEmpty();
    }

    /// #1998: `jbct add-slice`, `jbct add-event` and `jbct add-persistence` write Java text blocks of their own, and each drifted from
    /// the formatter or the linter (a project that fails its own `format-check`/`lint` on the first build). The same two sensors, on
    /// what the adders write. The full Maven build of every variant is `generated-project-gate`.
    @Test
    void addedSources_currentFormatter_reportNoFormatDrift() {
        for (var file : allJavaSources(generateScaffoldWithEveryAdd())) {
            assertThat(isFormatted(file)).as("format-check must pass on %s (run 'mvn jbct:format' after editing templates)", file.getFileName())
                                         .isTrue();
        }
    }

    @Test
    void addedMainSources_currentLinter_reportNoLintErrors() {
        for (var file : mainJavaSources(generateScaffoldWithEveryAdd())) {
            assertThat(lintDiagnostics(file, DiagnosticSeverity.ERROR)).as("generated main source %s must have no lint errors", file.getFileName())
                                                                      .isEmpty();
        }
    }

    @Test
    void everyAdder_writesSomething_soTheTwoGatesAboveAreNotVacuous() {
        var names = generateScaffoldWithEveryAdd().stream().map(path -> path.getFileName().toString()).toList();

        assertThat(names).contains("Analytics.java", "OrderCreatedPublisher.java", "OrderCreatedSubscription.java", "SamplePersistence.java");
    }

    /// #2530: what the generators write is a model-conforming business layout. No retired layer segment names a package, the
    /// slices are use cases (`@UseCase` beside `@Slice`), and the persistence sample is I/O code in an `io` package: with two
    /// slices, at their lowest common ancestor.
    @Test
    void addedSources_followThePackageModel_businessNamesUseCaseAnchorsAndIoPackage() throws Exception {
        var main = mainJavaSources(generateScaffoldWithEveryAdd());
        var retired = Set.of("usecase", "domain", "adapter", "config", "persistence", "resource");

        for (var file : main) {
            var segments = tempDir.resolve("hello/src/main/java").relativize(file.getParent());

            for (var segment : segments) {
                assertThat(retired).as("package segment of %s", file.getFileName()).doesNotContain(segment.toString());
            }
        }

        assertThat(path(main, "SamplePersistence.java").getParent()).isEqualTo(tempDir.resolve("hello/src/main/java/org/example/hello/io"));
        assertThat(path(main, "OrderCreatedPublisher.java").getParent()).isEqualTo(tempDir.resolve("hello/src/main/java/org/example/hello/shared"));

        for (var slice : List.of("HelloWorld.java", "Analytics.java")) {
            assertThat(Files.readString(path(main, slice))).as("%s is a use case and a slice", slice).contains("@UseCase\n@Slice\n");
        }
    }

    /// #2527: with the I/O rules at error, a resource annotation on a slice-factory parameter fails the build of a generated
    /// project; the annotation belongs to a step factory. The generated `jbct.toml` is what judges here, so this also shows
    /// that the gates above run the I/O rules at all.
    @Test
    void resourceAnnotationOnSliceFactory_generatedProject_isIoError_stepFactoryFormIsClean() throws Exception {
        generateScaffold();

        assertThat(errorRules(readerSlice("static Reader reader(@Sql SqlConnector db) {\n        return Promise::success;\n    }")))
                  .contains("JBCT-IO-01");
        assertThat(errorRules(readerSlice("""
                                          interface LoadValue {
                                                  Promise<String> load(String key);

                                                  static LoadValue loadValue(@Sql SqlConnector db) {
                                                      return Promise::success;
                                                  }
                                              }

                                              static Reader reader(LoadValue loadValue) {
                                                  return loadValue::load;
                                              }""")))
                  .isEmpty();
    }

    /// The form `jbct add-persistence` documents: the persistence interface carries `@PgSql` itself, so the slice factory takes
    /// it unannotated. Annotating the parameter is the old form, and an error.
    @Test
    void addedPersistence_documentedInjection_isClean_annotatedParameterIsIoError() throws Exception {
        generateScaffoldWithEveryAdd();

        assertThat(errorRules(readerSlice("static Reader reader(SamplePersistence persistence) {\n        return Promise::success;\n    }")))
                  .isEmpty();
        assertThat(errorRules(readerSlice("static Reader reader(@PgSql SamplePersistence persistence) {\n        return Promise::success;\n    }")))
                  .contains("JBCT-IO-01");
    }

    private Path readerSlice(String members) throws Exception {
        var file = tempDir.resolve("hello/src/main/java/org/example/hello/reader/Reader.java");

        Files.createDirectories(file.getParent());
        Files.writeString(file, """
            package org.example.hello.reader;

            import org.example.hello.io.SamplePersistence;
            import org.pragmatica.aether.resource.db.PgSql;
            import org.pragmatica.aether.resource.db.Sql;
            import org.pragmatica.aether.resource.db.SqlConnector;
            import org.pragmatica.aether.slice.annotation.Slice;
            import org.pragmatica.lang.Promise;
            import org.pragmatica.lang.UseCase;


            /// Reader slice.
            @UseCase
            @Slice
            public interface Reader {
                Promise<String> read(String key);

                %s
            }
            """.formatted(members));

        return file;
    }

    private List<String> errorRules(Path file) {
        return lintDiagnostics(file, DiagnosticSeverity.ERROR).stream().map(Diagnostic::ruleId).toList();
    }

    private static Path path(List<Path> files, String name) {
        return files.stream().filter(file -> file.getFileName().toString().equals(name)).findFirst().orElseThrow();
    }

    private List<Path> generateScaffoldWithEveryAdd() {
        var files = new java.util.ArrayList<>(generateScaffold());
        var projectDir = tempDir.resolve("hello");

        SliceAdder.sliceAdder(projectDir, "Analytics")
                  .flatMap(SliceAdder::addSlice)
                  .onFailure(cause -> fail("add-slice failed: " + cause.message()))
                  .onSuccess(files::addAll);
        EventAdder.eventAdder(projectDir, "order-created")
                  .flatMap(EventAdder::addEvent)
                  .onFailure(cause -> fail("add-event failed: " + cause.message()))
                  .onSuccess(files::addAll);
        PersistenceAdder.persistenceAdder(projectDir)
                        .flatMap(PersistenceAdder::addPersistence)
                        .onFailure(cause -> fail("add-persistence failed: " + cause.message()))
                        .onSuccess(files::addAll);

        return files;
    }

    private List<Path> generateScaffold() {
        var projectDir = tempDir.resolve("hello");

        return SliceProjectInitializer.sliceProjectInitializer(projectDir,
                                                               "org.example",
                                                               "hello",
                                                               "HelloWorld",
                                                               VERSION,
                                                               VERSION,
                                                               VERSION)
                                      .flatMap(SliceProjectInitializer::initialize)
                                      .onFailure(cause -> fail("Scaffold generation failed: " + cause.message()))
                                      .or(List.of());
    }

    /// Every generated `.java` — the scaffold binds `format-check` with `includeTests=true`.
    private List<Path> allJavaSources(List<Path> files) {
        return files.stream()
                    .filter(p -> p.getFileName().toString().endsWith(".java"))
                    .toList();
    }

    /// Only `src/main/java` sources — the scaffold binds `lint` with `includeTests=false`, so the
    /// build never lints test sources (void `@Test` methods are standard JUnit, not a JBCT slice).
    private List<Path> mainJavaSources(List<Path> files) {
        return allJavaSources(files).stream()
                                    .filter(p -> p.toString().contains(mainMarker()))
                                    .toList();
    }

    private static String mainMarker() {
        return Path.of("src", "main", "java").toString();
    }

    private boolean isFormatted(Path file) {
        var formatter = FlowFormatter.flowFormatter(config().formatter());

        return SourceFile.sourceFile(file)
                         .flatMap(formatter::isFormatted)
                         .onFailure(cause -> fail("Format check errored on " + file + ": " + cause.message()))
                         .or(false);
    }

    private List<Diagnostic> lintDiagnostics(Path file, DiagnosticSeverity severity) {
        var linter = CstLinter.cstLinter(LintContext.fromConfig(config()));

        return SourceFile.sourceFile(file)
                         .flatMap(linter::lint)
                         .onFailure(cause -> fail("Lint errored on " + file + ": " + cause.message()))
                         .or(List.<Diagnostic>of())
                         .stream()
                         .filter(d -> d.severity() == severity)
                         .toList();
    }

    private JbctConfig config() {
        return ConfigLoader.load(Option.some(tempDir.resolve("hello").resolve("jbct.toml")), Option.none()).unwrap();
    }
}
