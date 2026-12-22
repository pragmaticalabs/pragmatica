package org.pragmatica.jbct.lint.cst;

import java.io.IOException;
import java.lang.ref.Reference;
import java.lang.ref.WeakReference;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import org.pragmatica.jbct.lint.cst.RootResolver.Request;
import org.pragmatica.jbct.lint.cst.RootResolver.RootPlan;
import org.pragmatica.jbct.lint.cst.RunOutcome.FileResult;
import org.pragmatica.jbct.lint.cst.RunOutcome.FormatAction;
import org.pragmatica.jbct.lint.cst.RunOutcome.Invocation;
import org.pragmatica.jbct.lint.cst.RunOutcome.RunResult;
import org.pragmatica.jbct.lint.cst.RunOutcome.Surface;
import org.pragmatica.jbct.lint.cst.RunOutcome.Threads;
import org.pragmatica.jbct.parser.Cursor;
import org.pragmatica.jbct.parser.Java25Parser;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;


/// A run on several threads (#4336): the result of the one-thread run, files that are written stay on the caller's
/// thread, and nothing in the result keeps a syntax tree alive.
class LintRunThreadsTest {
    private static final int FILES = 24;

    @TempDir
    Path temp;

    private Path sources;

    @BeforeEach
    void createSources() throws IOException {
        sources = Files.createDirectories(temp.resolve("src/main/java/p"));
        for (int i = 0; i < FILES; i++) {
            Files.writeString(file(i), "package p;\nclass C%02d{ String name() { return null; }   }\n".formatted(i));
        }
    }

    @Test
    void perform_returnsTheOneThreadResult_atEveryThreadCount() {
        for (var invocation : reading()) {
            var expected = perform(invocation, 1, new Java25Parser()::parse);

            assertEquals(FILES,
                         expected.files().size());
            for (var threads : List.of(2, 4, 8)) {
                assertEquals(expected,
                             perform(invocation, threads, new Java25Parser()::parse),
                             invocation.command() + " at " + threads);
            }
        }
    }

    /// The first file is parsed only after all others were.
    @Test
    void perform_keepsTheListOrder_whenTheFirstFileFinishesLast() {
        var others = new CountDownLatch(FILES - 1);
        var result = perform(Invocation.check(Surface.CLI), 4, source -> parsedAfter(others, source));

        assertEquals(perform(Invocation.check(Surface.CLI), 1, new Java25Parser()::parse), result);
        assertEquals(file(0),
                     result.files().stream().map(FileResult::file).findFirst().orElseThrow());
    }

    private static Result<Cursor> parsedAfter(CountDownLatch others, String source) {
        if (source.contains("class C00{")) {
            await(others);
        } else {
            others.countDown();
        }

        return new Java25Parser().parse(source);
    }

    @Test
    void perform_actsOnSeveralThreads_whenItOnlyReads() {
        for (var invocation : reading()) {
            var used = threadsOf(invocation);

            assertFalse(used.contains(Thread.currentThread()),
                        invocation.command().toString());
        }
    }

    @Test
    void perform_staysOnTheCallersThread_whenItWritesFiles() {
        var format = Invocation.format(Surface.CLI, FormatAction.WRITE).fold(cause -> fail(cause.message()),
                                                                             asked -> asked);

        assertEquals(Set.of(Thread.currentThread()),
                     threadsOf(format));
        assertEquals(Set.of(Thread.currentThread()),
                     threadsOf(Invocation.process(Surface.MAVEN, false)));
    }

    @Test
    void perform_leavesLaterFilesUntouched_whenAWritingRunDiesOnAFile() throws IOException {
        var format = Invocation.format(Surface.CLI, FormatAction.WRITE).fold(cause -> fail(cause.message()),
                                                                             asked -> asked);
        var before = Files.readString(file(6));
        var death = new IllegalStateException("file 5");

        assertSame(death,
                   assertThrows(IllegalStateException.class,
                                () -> perform(format, 8, source -> dyingOn("C05", death, source))));
        assertFalse(before.replace("06", "04").equals(Files.readString(file(4))),
                    "the file before was formatted");
        assertEquals(before, Files.readString(file(6)));
    }

    /// C09 dies before C03 does; the run reports C03, as one thread would.
    @Test
    void perform_reportsTheFirstFileInListOrder_whenTwoDie() {
        var laterDied = new CountDownLatch(1);
        var first = new IllegalStateException("C03");
        var thrown = assertThrows(IllegalStateException.class,
                                  () -> perform(Invocation.lint(Surface.CLI),
                                                8,
                                                source -> dying(source, laterDied, first)));

        assertSame(first, thrown);
    }

    private static Result<Cursor> dying(String source, CountDownLatch laterDied, RuntimeException first) {
        if (source.contains("class C09{")) {
            laterDied.countDown();

            throw new IllegalStateException("C09");
        }

        if (source.contains("class C03{")) {
            await(laterDied);
        }

        return dyingOn("C03", first, source);
    }

    private static Result<Cursor> dyingOn(String name, RuntimeException death, String source) {
        if (source.contains("class " + name + "{")) {
            throw death;
        }

        return new Java25Parser().parse(source);
    }

    @Test
    void perform_returnsAResultThatHoldsNoTree() {
        var trees = new ConcurrentLinkedQueue<WeakReference<Object>>();
        var result = perform(Invocation.check(Surface.CLI), 4, source -> remembered(source, trees));

        assertEquals(FILES, trees.size());
        assertTrue(collected(trees), "a tree is still reachable from the result of the run");
        Reference.reachabilityFence(result);
    }

    private static Result<Cursor> remembered(String source, Queue<WeakReference<Object>> trees) {
        return new Java25Parser().parse(source)
                                 .onSuccess(tree -> trees.add(new WeakReference<>(tree.cst())));
    }

    private static boolean collected(Queue<WeakReference<Object>> trees) {
        for (int i = 0; i < 100 && trees.stream().anyMatch(tree -> tree.get() != null); i++) {
            System.gc();
            sleep(20);
        }

        return trees.stream()
                    .allMatch(tree -> tree.get() == null);
    }

    /// Every invocation that writes no file.
    private static List<Invocation> reading() {
        return List.of(Invocation.check(Surface.CLI),
                       Invocation.lint(Surface.CLI),
                       Invocation.formatCheck(Surface.MAVEN),
                       Invocation.score(Surface.CLI, Option.none()),
                       Invocation.format(Surface.CLI, FormatAction.DRY_RUN).fold(cause -> fail(cause.message()),
                                                                                 asked -> asked));
    }

    private Set<Thread> threadsOf(Invocation invocation) {
        var used = ConcurrentHashMap.<Thread> newKeySet();

        perform(invocation, 8, source -> recorded(source, used));

        return used;
    }

    private static Result<Cursor> recorded(String source, Set<Thread> used) {
        used.add(Thread.currentThread());

        return new Java25Parser().parse(source);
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

    private Path file(int index) {
        return sources.resolve("C%02d.java".formatted(index));
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(30, TimeUnit.SECONDS), "the other files were not parsed beside this one");
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
