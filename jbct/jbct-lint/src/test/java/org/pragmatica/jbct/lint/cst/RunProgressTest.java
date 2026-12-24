package org.pragmatica.jbct.lint.cst;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.IntStream;

import org.pragmatica.jbct.lint.cst.RootResolver.Request;
import org.pragmatica.jbct.lint.cst.RunOutcome.Invocation;
import org.pragmatica.jbct.lint.cst.RunOutcome.Surface;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.fail;


/// The progress line of a long run (#4336): on stderr, every 500 files, nothing below that and nothing on stdout.
class RunProgressTest {
    @TempDir
    Path temp;

    @Test
    void perform_printsNothing_forFewerThan500Files() throws IOException {
        var printed = printedBy(499);

        assertEquals("", printed.err());
        assertEquals("", printed.out());
    }

    @Test
    void perform_reportsEvery500Files_onStderrOnly() throws IOException {
        var printed = printedBy(1001);

        assertEquals(List.of("jbct: 500/1001 files", "jbct: 1000/1001 files"),
                     printed.err()
                            .lines()
                            .toList());
        assertEquals("", printed.out());
    }

    /// Counting and printing are one step: with two, a thread that stalls between them prints its number after a higher one.
    @Test
    void finished_printsOnlyGrowingNumbers_underManyThreads() {
        var files = IntStream.range(0, 200_000).boxed().toList();
        var progress = RunProgress.runProgress(files.size());
        var err = new ByteArrayOutputStream();
        var originalErr = System.err;

        System.setErr(new PrintStream(err));
        try {
            FileWorkers.inOrder(files, 8, progress::finished);
        } finally {
            System.setErr(originalErr);
        }

        assertEquals(IntStream.rangeClosed(1, 400).mapToObj(i -> "jbct: " + i * 500 + "/200000 files").toList(),
                     err.toString().lines().toList());
    }

    private record Printed(String out, String err) {}

    private Printed printedBy(int files) throws IOException {
        var sources = Files.createDirectories(temp.resolve("src/main/java/p"));

        for (int i = 0; i < files; i++) {
            Files.writeString(sources.resolve("C" + i + ".java"), "package p;\n\nclass C" + i + " {}\n");
        }

        var plan = RootResolver.resolve(Request.request(List.of(temp.resolve("src/main/java"))))
                               .fold(cause -> fail("resolve failed: " + cause.message()), resolved -> resolved);
        var out = new ByteArrayOutputStream();
        var err = new ByteArrayOutputStream();
        var originalOut = System.out;
        var originalErr = System.err;

        System.setOut(new PrintStream(out));
        System.setErr(new PrintStream(err));
        try {
            LintRun.lintRun(plan)
                   .perform(Invocation.lint(Surface.CLI))
                   .onFailure(cause -> fail("perform failed: " + cause.message()));
        } finally {
            System.setOut(originalOut);
            System.setErr(originalErr);
        }

        return new Printed(out.toString(), err.toString());
    }
}
