package org.pragmatica.jbct.lint.cst;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.pragmatica.jbct.lint.Diagnostic;
import org.pragmatica.jbct.lint.LintContext;
import org.pragmatica.jbct.lint.cst.RootResolver.Request;
import org.pragmatica.jbct.lint.cst.RootResolver.RootPlan;
import org.pragmatica.jbct.lint.cst.RunOutcome.FormatAction;
import org.pragmatica.jbct.lint.cst.RunOutcome.Invocation;
import org.pragmatica.jbct.lint.cst.RunOutcome.Kind;
import org.pragmatica.jbct.lint.cst.RunOutcome.Line;
import org.pragmatica.jbct.lint.cst.RunOutcome.RunResult;
import org.pragmatica.jbct.lint.cst.RunOutcome.Surface;
import org.pragmatica.jbct.lint.cst.RunOutcome.Threads;
import org.pragmatica.jbct.parser.Cursor;
import org.pragmatica.jbct.parser.Java25Parser;
import org.pragmatica.jbct.shared.SourceFile;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;


/// One file that jbct fails on ends that file's work, not the run (#4392); files without code are valid.
class LintRunCrashTest {
    private static final int FILES = 12;
    private static final int BROKEN = 5;

    @TempDir
    Path temp;

    @ParameterizedTest
    @ValueSource(ints = {1, 4, 8})
    void perform_reportsTheFailingFileInItsPlace_andChecksTheOthers(int threads) throws IOException {
        createSources();
        var result = perform(Invocation.check(Surface.CLI), threads, dying(() -> new IllegalStateException("boom")));
        var errors = result.before().stream().map(Line::text).toList();
        var named = "jbct failed on " + file(BROKEN) + ": java.lang.IllegalStateException: boom";

        assertEquals(Kind.CRASHED,
                     result.verdict().kind());
        assertEquals(Option.some(named),
                     result.verdict().failure());
        assertEquals(FILES,
                     result.files().size());
        assertEquals(file(BROKEN),
                     result.files().get(BROKEN).file());
        assertTrue(errors.stream().anyMatch(text -> text.contains(named)),
                   () -> String.join("\n", errors));
        assertEquals(FILES - 1,
                     result.findings().stream().map(Diagnostic::file).distinct().count());
        assertEquals(perform(Invocation.check(Surface.CLI), 1, dying(() -> new IllegalStateException("boom"))).before(),
                     result.before());
    }

    @Test
    void perform_guardsAStackOverflow_underEveryInvocation() throws IOException {
        createSources();
        for (var invocation : List.of(Invocation.lint(Surface.MAVEN),
                                      Invocation.formatCheck(Surface.MAVEN),
                                      Invocation.score(Surface.CLI, Option.none()))) {
            var result = perform(invocation, 4, dying(StackOverflowError::new));

            assertEquals(Kind.CRASHED,
                         result.verdict().kind());
            assertEquals(Option.some("jbct failed on " + file(BROKEN) + ": java.lang.StackOverflowError"),
                         result.verdict().failure());
            assertEquals(1,
                         result.unanalysed().size());
        }
    }

    @Test
    void perform_doesNotSwallowOutOfMemory() throws IOException {
        createSources();
        assertThrows(OutOfMemoryError.class,
                     () -> perform(Invocation.check(Surface.CLI), 4, dying(OutOfMemoryError::new)));
    }

    @Test
    void crashText_namesTheRule() {
        var rule = new CstLintRule() {
            @Override
            public String ruleId() {
                return "JBCT-TEST-01";
            }

            @Override
            public Stream<Diagnostic> analyze(Cursor root, String source, LintContext ctx) {
                return Stream.of("x").map(_ -> {
                    throw new StackOverflowError();
                });
            }
        };
        var source = new SourceFile(Path.of("A.java"), "class A {}\n");
        var tree = new Java25Parser().parse(source.content()).fold(cause -> fail(cause.message()), parsed -> parsed);
        var failure = assertThrows(CstLinter.RuleFailure.class,
                                   () -> CstLinter.analyzed(rule, tree, source, LintContext.defaultContext()));

        assertEquals("rule JBCT-TEST-01: java.lang.StackOverflowError", FileAction.crashText(failure));
    }

    @Test
    void perform_countsACrashedFile_asCrashedAndNotAsUnparseable() throws IOException {
        createSources();
        var result = perform(Invocation.check(Surface.CLI), 1, dying(StackOverflowError::new));
        var text = allLines(result);

        assertTrue(text.contains("11 of 12 file(s), 1 CRASHED"), text);
        assertTrue(text.contains("Tool failures: 1"), text);
        assertFalse(text.contains("UNPARSEABLE"), text);
        assertFalse(text.contains("Parse errors"), text);
        assertFalse(text.contains("could not be read or parsed"), text);
    }

    @Test
    void perform_score_countsTheCrashedFileAsUnanalysed() throws IOException {
        createSources();
        for (int i = 0; i < FILES; i++) {
            if (i != BROKEN && i != 0) {
                Files.delete(file(i));
            }
        }

        var result = perform(Invocation.score(Surface.CLI, Option.none()),
                             1,
                             dying(StackOverflowError::new));
        var score = result.score().fold(() -> fail("no score"), scored -> scored);

        assertEquals(1, score.filesAnalyzed());
        assertEquals(1, score.filesUnanalyzed());
        assertEquals("1 of 2 file(s), 1 CRASHED",
                     score.coverage().render());
    }

    @Test
    void perform_lintsAFile_withCharactersOutsideTheBasicPlaneBeforeAComment() throws IOException {
        var sources = Files.createDirectories(temp.resolve("src/main/java/p"));

        Files.writeString(temp.resolve("jbct.toml"), "[project]\nbasePackage = \"p\"\n");
        Files.writeString(sources.resolve("Face.java"),
                          "package p;\n\nfinal class Face {\n    String face = \""
                         + "\uD83D\uDE00".repeat(50)
                         + "\";\n} // tail\n");
        var result = perform(Invocation.lint(Surface.CLI), 1, new Java25Parser()::parse);

        assertEquals(List.of(), result.unanalysed(), () -> allLines(result));
        assertTrue(result.executionSuccessful(),
                   () -> result.verdict()
                               .toString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "  \n\t\n", "// only a comment\n", "/* only\n   a comment */\n"})
    void perform_findsNothing_inAFileWithoutCode(String content) throws IOException {
        var sources = Files.createDirectories(temp.resolve("src/main/java/p"));
        var empty = sources.resolve("Empty.java");

        Files.writeString(temp.resolve("jbct.toml"), "[project]\nbasePackage = \"p\"\n");
        Files.writeString(sources.resolve("Full.java"), "package p;\n\nfinal class Full {}\n");
        Files.writeString(empty, content);
        for (var invocation : List.of(Invocation.check(Surface.CLI),
                                      Invocation.lint(Surface.CLI),
                                      Invocation.formatCheck(Surface.CLI),
                                      Invocation.score(Surface.CLI, Option.none()),
                                      writing())) {
            var result = perform(invocation, 1, new Java25Parser()::parse);

            assertEquals(List.of(),
                         result.findings().stream().filter(finding -> finding.file()
                                                                             .endsWith("Empty.java")).toList(),
                         invocation::toString);
            assertEquals(List.of(), result.unanalysed(), invocation::toString);
            assertTrue(result.executionSuccessful(), () -> invocation + ": " + result.verdict());
            assertEquals(content, Files.readString(empty));
        }
    }

    private static String allLines(RunResult result) {
        return Stream.concat(result.before().stream(),
                             result.after().stream())
                     .map(Line::text)
                     .collect(Collectors.joining("\n"));
    }

    private static Invocation writing() {
        return Invocation.format(Surface.CLI, FormatAction.WRITE).fold(cause -> fail(cause.message()), asked -> asked);
    }

    private void createSources() throws IOException {
        Files.createDirectories(temp.resolve("src/main/java/p"));
        for (int i = 0; i < FILES; i++) {
            Files.writeString(file(i), "package p;\nclass C%02d{ String name() { return null; }   }\n".formatted(i));
        }
    }

    private Path file(int index) {
        return temp.resolve("src/main/java/p")
                   .resolve("C%02d.java".formatted(index));
    }

    private static Function<String, Result<Cursor>> dying(Supplier<Throwable> death) {
        return source -> {
            if (source.contains("class C%02d{".formatted(BROKEN))) {
                LintRunCrashTest.<RuntimeException> sneak(death.get());
            }

            return new Java25Parser().parse(source);
        };
    }

    @SuppressWarnings("unchecked")
    private static <T extends Throwable> void sneak(Throwable failure) throws T {
        throw (T) failure;
    }

    private RunResult perform(Invocation invocation, int threads, Function<String, Result<Cursor>> parser) {
        return Threads.threads(threads, "threads")
                      .map(invocation::withThreads)
                      .flatMap(LintRun.lintRun(plan(),
                                               parser)::perform)
                      .fold(cause -> fail(cause.message()),
                            result -> result);
    }

    private RootPlan plan() {
        return RootResolver.resolve(Request.request(List.of(temp.resolve("src/main/java")))).fold(cause -> fail(cause.message()),
                                                                                                  plan -> plan);
    }
}
