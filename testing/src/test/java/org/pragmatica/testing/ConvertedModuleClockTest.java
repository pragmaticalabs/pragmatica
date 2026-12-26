package org.pragmatica.testing;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

import org.pragmatica.testlogging.SourceWalk;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;


/// Code whose tests hold the clock must read time, arm timers and start threads only through
/// `org.pragmatica.lang.utils.Time` and what is built on it. One direct read is worse than none: half of the code then
/// sees 30 s pass and the other half does not. This refuses such reads in every entry of [#CONVERTED]; a module, or one
/// package or file of it, joins the list in the change that converts it.
class ConvertedModuleClockTest {
    /// Relative to the repository root: a module directory (its `src/main/java` is read), or a source directory or
    /// single source file under some `src/main/java`, for a module or package that is only partly converted.
    private static final List<String> CONVERTED =
        List.of("integrations/swim",
                "integrations/consensus/src/main/java/org/pragmatica/consensus/leader",
                "integrations/dht/src/main/java/org/pragmatica/dht/holder",
                "aether/aether-invoke/src/main/java/org/pragmatica/aether/invoke/CronExpression.java",
                "aether/aether-invoke/src/main/java/org/pragmatica/aether/invoke/ScheduledTaskClaims.java",
                "aether/aether-invoke/src/main/java/org/pragmatica/aether/invoke/ScheduledTaskManager.java",
                "aether/aether-invoke/src/main/java/org/pragmatica/aether/invoke/ScheduledTaskRegistry.java",
                "integrations/dht/src/main/java/org/pragmatica/dht/DHTRebalancer.java",
                "integrations/dht/src/main/java/org/pragmatica/dht/DeparturePushRun.java",
                "integrations/dht/src/main/java/org/pragmatica/dht/DepartureWindow.java",
                "aether/resource/interceptors/src/main/java/org/pragmatica/aether/resource/interceptor/CacheMethodInterceptor.java",
                "aether/aether-deployment/src/main/java/org/pragmatica/aether/deployment/membership/ntt/DrainProcedure.java");

    private static final Pattern DIRECT = Pattern.compile(String.join("|",
                                                                      "System\\s*(\\.|::)\\s*(nanoTime|currentTimeMillis)",
                                                                      "\\b(Instant|LocalDateTime|LocalDate|LocalTime|ZonedDateTime|OffsetDateTime)\\s*(\\.|::)\\s*now\\b",
                                                                      "\\bClock\\s*\\.\\s*(system\\w*|tick\\w*)\\s*\\(",
                                                                      "\\bExecutors\\s*(\\.|::)\\s*new\\w+",
                                                                      "\\bnew\\s+(Scheduled)?ThreadPoolExecutor\\b",
                                                                      "\\bnew\\s+(ForkJoinPool|Timer|Thread|VirtualThreadScheduler)\\s*[(<]",
                                                                      "\\bThread\\s*(\\.|::)\\s*(of(Virtual|Platform)|startVirtualThread|sleep|currentThread\\(\\)\\.sleep)\\b",
                                                                      "\\bForkJoinPool\\s*\\.\\s*commonPool\\b",
                                                                      "\\bCompletableFuture\\s*\\.\\s*(supplyAsync|runAsync|delayedExecutor)\\b"));

    private static final Pattern COMMENTS_AND_STRINGS =
        Pattern.compile("\"\"\"(?s:.*?)\"\"\"|\"(\\\\.|[^\"\\\\\\n])*\"|'(\\\\.|[^'\\\\\\n])+'|//[^\\n]*|/\\*(?s:.*?)\\*/");

    @Test
    void convertedModules_readNoClockAndStartNoThreadOfTheirOwn() {
        var root = repositoryRoot();

        assertThat(CONVERTED.stream()
                            .flatMap(module -> violations(root.resolve(module)).stream())
                            .toList()).isEmpty();
    }

    @Test
    void violations_directUses_areReportedWithFileAndLine(@TempDir Path module) throws IOException {
        var uses = List.of("var a = System.nanoTime();",
                           "LongSupplier b = System::currentTimeMillis;",
                           "var c = Instant.now();",
                           "var d = Executors.newSingleThreadScheduledExecutor();",
                           "var e = new ScheduledThreadPoolExecutor(1);",
                           "new Thread(task).start();",
                           "Thread.ofVirtual().start(task);",
                           "Thread." + "sleep(10);",
                           "CompletableFuture.runAsync(task);",
                           "var f = Clock.systemUTC();");

        write(module, "class Direct {\n" + String.join("\n", uses) + "\n}\n");

        assertThat(violations(module)).hasSize(uses.size())
                                      .first()
                                      .asString()
                                      .endsWith("Sample.java:2: System.nanoTime");
    }

    @Test
    void violations_timeCommentsAndStrings_areAccepted(@TempDir Path module) throws IOException {
        write(module, """
                      /// Instead of System.nanoTime() use Time.
                      class Fine {
                          long a = Time.nanos(); /* Instant.now() */
                          String b = "new Thread(x)"; // Thread.yield(), Instant.now()
                          Thread c = Time.start("x", task);
                          Thread d = Thread.currentThread();
                      }
                      """);

        assertThat(violations(module)).isEmpty();
    }

    @Test
    void violations_moduleWithoutSources_isReported(@TempDir Path module) {
        assertThat(violations(module)).singleElement()
                                      .asString()
                                      .contains("no src/main/java");
    }

    @Test
    void violations_sourceDirectoryEntry_isReadAsItIs(@TempDir Path module) throws IOException {
        write(module, "class Direct {\n    long a = System.nanoTime();\n}\n");

        assertThat(violations(module.resolve("src/main/java"))).singleElement()
                                                               .asString()
                                                               .endsWith("Sample.java:2: System.nanoTime");
    }

    @Test
    void violations_missingSourceDirectoryEntry_isReported(@TempDir Path module) {
        assertThat(violations(module.resolve("src/main/java/gone"))).singleElement()
                                                                    .asString()
                                                                    .contains("no such source directory");
    }

    @Test
    void violations_sourceFileEntry_readsThatFileOnly(@TempDir Path module) throws IOException {
        write(module, "class Direct {\n    long a = System.nanoTime();\n}\n");
        Files.writeString(module.resolve("src/main/java/Fine.java"), "class Fine {}\n");

        assertThat(violations(module.resolve("src/main/java/Sample.java"))).singleElement()
                                                                           .asString()
                                                                           .endsWith("Sample.java:2: System.nanoTime");
        assertThat(violations(module.resolve("src/main/java/Fine.java"))).isEmpty();
    }

    @Test
    void violations_missingSourceFileEntry_isReported(@TempDir Path module) {
        assertThat(violations(module.resolve("src/main/java/Gone.java"))).singleElement()
                                                                         .asString()
                                                                         .contains("no such source file");
    }

    private static void write(Path module, String source) throws IOException {
        var dir = Files.createDirectories(module.resolve("src/main/java"));

        Files.writeString(dir.resolve("Sample.java"), source);
    }

    private static List<String> violations(Path entry) {
        var isSourceDirectory = entry.toString()
                                     .replace('\\', '/')
                                     .contains("src/main/java");
        var sources = isSourceDirectory ? entry : entry.resolve("src/main/java");

        if (entry.toString().endsWith(".java")) {
            return Files.isRegularFile(entry) ? violationsIn(entry) : List.of(entry + ": no such source file");
        }

        if (!Files.isDirectory(sources)) {
            return List.of(entry + (isSourceDirectory ? ": no such source directory" : ": no src/main/java"));
        }

        try {
            return SourceWalk.files(sources)
                             .stream()
                             .filter(file -> file.toString()
                                            .endsWith(".java"))
                        .flatMap(file -> violationsIn(file).stream())
                        .toList();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static List<String> violationsIn(Path file) {
        try {
            var code = COMMENTS_AND_STRINGS.matcher(Files.readString(file))
                                           .replaceAll(match -> "\n".repeat((int) match.group()
                                                                                      .chars()
                                                                                      .filter(ch -> ch == '\n')
                                                                                      .count()));
            var found = new ArrayList<String>();
            var matcher = DIRECT.matcher(code);

            while (matcher.find()) {
                var line = code.substring(0, matcher.start())
                               .chars()
                               .filter(ch -> ch == '\n')
                               .count() + 1;

                found.add(file + ":" + line + ": " + matcher.group());
            }

            return found;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static Path repositoryRoot() {
        var dir = Path.of("")
                      .toAbsolutePath();

        while (dir.getParent() != null && !Files.isDirectory(dir.resolve("testing/src"))) {
            dir = dir.getParent();
        }

        return dir;
    }
}
