package org.pragmatica.jbct.maven;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Properties;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.pragmatica.jbct.lint.cst.LintRun;
import org.pragmatica.jbct.lint.cst.RootResolver.RootPlan;
import org.pragmatica.jbct.lint.cst.RunOutcome.Invocation;
import org.pragmatica.jbct.lint.cst.RunOutcome.RunResult;
import org.pragmatica.jbct.lint.cst.RunOutcome.Threads;

import org.pragmatica.jbct.lint.cst.RunOutcome.Level;
import org.apache.maven.execution.DefaultMavenExecutionRequest;
import org.apache.maven.execution.DefaultMavenExecutionResult;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.plugin.Mojo;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugin.logging.SystemStreamLog;
import org.apache.maven.project.MavenProject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.pragmatica.lang.Result;

import static org.assertj.core.api.Assertions.assertThat;

/// #2525 P2c: what the shared resolver and run decide (roots, modes, counts, summary, verdict, failure message) is what
/// every Maven goal logs and fails with.
///
/// T1 builds a business and an infrastructure module and compares the goals' findings with the findings
/// `CliSharedRunTest` expects for the same tree: through either front end it gives the same roots and modes. The tree is a directory holding two modules, both MAIN roots; a goal reaches it as its
/// `sourceDirectory` with no declared test directory (the CLI takes the directory as an argument), so each module's own
/// `src/main/java` is its root and the test-root rule is the module-relative one in both front ends.
class MojoSharedRunTest {
    private static final String USER_HOME = "user.home";
    private static final String MODE = "jbct.mode";
    private static final String ARCH_02 = "JBCT-ARCH-02";
    private static final String IO_02 = "JBCT-IO-02";
    private static final String NAM_07 = "JBCT-NAM-07";
    private static final String RET_03 = "JBCT-RET-03";
    private static final String NOTHING_LINTED = "Nothing was linted: ";

    @TempDir
    Path tempDir;

    private final List<String> logs = new ArrayList<>();
    private final List<String> entries = new ArrayList<>();
    private final RunCapture capture = new RunCapture();
    private String savedUserHome;
    private Path repo;

    @BeforeEach
    void fixture() throws Exception {
        savedUserHome = System.getProperty(USER_HOME);
        System.setProperty(USER_HOME, tempDir.resolve("home").toString());
        System.clearProperty(MODE);
        repo = Files.createDirectories(tempDir.resolve("repo"));
        Files.createDirectories(repo.resolve(".git"));
    }

    @AfterEach
    void restore() {
        System.setProperty(USER_HOME, savedUserHome);
        System.clearProperty(MODE);
    }

    // ---- the fixture, identical to CliSharedRunTest

    private static final List<String> BOTH_MODULES_FINDINGS = List.of("JBCT-ARCH-02@biz", "JBCT-IO-02@biz", "JBCT-RET-03@biz", "JBCT-NAM-07@biz", "JBCT-RET-03@infra");

    /// A business module `biz` and an infrastructure module `infra` below one repository root.
    private void bothModules() throws Exception {
        Files.createDirectories(repo.resolve(".git"));
        module("biz", "mode = \"business\"\n");
        module("infra", "mode = \"infrastructure\"\n");
    }

    private Path module(String name, String lintSection) throws Exception {
        var module = Files.createDirectories(repo.resolve(name));

        Files.writeString(module.resolve("pom.xml"), "<project/>\n");
        Files.writeString(module.resolve("jbct.toml"), "[project]\nbasePackage = \"org.acme." + name + "\"\n[lint]\n" + lintSection);

        var source = Files.createDirectories(module.resolve("src/main/java/org/acme/" + name + "/domain/pricing"));

        Files.writeString(source.resolve(name + "Price.java"), violating(name));

        return module.resolve("src/main/java");
    }

    private static String violating(String name) {
        return """
               package org.acme.%s.domain.pricing;

               public class %sPrice {
                   Object run() {
                       var attempt = Result.lift(Err::new, () -> 1);
                       return null;
                   }
               }
               """.formatted(name, name);
    }

    // ---- wiring

    private <M extends AbstractJbctMojo> M wire(M mojo, Path sourceDirectory, Path testDirectory, Properties userProperties) {
        var mavenProject = new MavenProject();
        var request = new DefaultMavenExecutionRequest();

        mavenProject.setFile(new File(repo.toFile(), "pom.xml"));
        request.setUserProperties(userProperties);
        mojo.project = mavenProject;
        capture.on(mojo);
        mojo.session = new MavenSession(null, null, request, new DefaultMavenExecutionResult());
        mojo.sourceDirectory = sourceDirectory.toFile();
        mojo.testSourceDirectory = testDirectory == null
                                   ? null
                                   : testDirectory.toFile();
        mojo.setLog(new SystemStreamLog() {
            @Override
            public void info(CharSequence content) {
                logs.add(content.toString());
                entries.add("INFO " + content);
            }

            @Override
            public void debug(CharSequence content) {
                entries.add("DEBUG " + content);
            }

            @Override
            public void warn(CharSequence content) {
                logs.add(content.toString());
                entries.add("WARN " + content);
            }

            @Override
            public void error(CharSequence content) {
                logs.add(content.toString());
                entries.add("ERROR " + content);
            }
        });

        return mojo;
    }

    private static void includeTests(Object mojo, boolean value) throws Exception {
        var field = mojo.getClass().getDeclaredField("includeTests");

        field.setAccessible(true);
        field.setBoolean(mojo, value);
    }

    private Optional<Exception> run(AbstractJbctMojo mojo, boolean includeTests) throws Exception {
        includeTests(mojo, includeTests);
        logs.clear();
        entries.clear();
        var outcome = attempt(mojo);

        capture.assertLogged(logs);

        return outcome;
    }

    private static Optional<Exception> attempt(Mojo mojo) {
        try {
            mojo.execute();

            return Optional.empty();
        } catch (Exception e) {
            return Optional.of(e);
        }
    }

    private String text(Optional<Exception> outcome) {
        return String.join("\n", logs) + outcome.map(e -> "\n" + e.getMessage()).orElse("");
    }

    private static String root(Path path) {
        return path.toAbsolutePath().normalize().toString();
    }

    private static int count(String text, String needle) {
        return text.split(Pattern.quote(needle), -1).length - 1;
    }

    /// The findings of a run as `rule@module`, read off the file name a diagnostic carries.
    private List<String> findings() {
        return logs.stream()
                   .filter(line -> line.startsWith("[JBCT-"))
                   .map(line -> line.substring(1, line.indexOf(']')) + "@" + (line.contains("bizPrice") ? "biz" : "infra"))
                   .toList();
    }

    private LintMojo lint(Path main, Path test) {
        return wire(new LintMojo(), main, test, new Properties());
    }

    // ---- T1 (Maven half): one run over a business and an infrastructure module, the shared tree and the shared text

    @Test
    void t1_aBusinessAndAnInfrastructureModule_giveEachRootItsOwnMode_andLogTheSharedText() throws Exception {
        bothModules();

        run(wire(new LintMojo(), repo, null, new Properties()), false);

        assertThat(findings()).containsExactlyInAnyOrderElementsOf(BOTH_MODULES_FINDINGS);
        capture.assertLogged(logs);
        assertThat(String.join("\n", logs)).contains("mode=business (from ").contains("mode=infrastructure (from ");
        assertThat(String.join("\n", logs)).doesNotContain("test-root files");
    }

    @Test
    void t1_check_countsTheSameFindingsAsTheCliCheck() throws Exception {
        bothModules();
        var text = text(run(wire(new CheckMojo(), repo, null, new Properties()), false));

        assertThat(count(text, ARCH_02)).isEqualTo(1);
        assertThat(count(text, RET_03)).isEqualTo(2);
        capture.assertLogged(logs);
        assertThat(text).contains("mode=business (from ").contains("mode=infrastructure (from ");
    }

    /// The goal's own log lines are the run's, in the run's order, and no others: the plan's messages, then `before`,
    /// then the findings, then `after`, each at its own level. Exact equality of the sequence, not containment (#2525;
    /// mutants P1 an extra `getLog()` line, P4 `before` and `after` swapped).
    @Test
    void t1_theGoalLogs_exactlyTheRunsLines_inTheRunsOrder() throws Exception {
        bothModules();

        run(wire(new LintMojo(), repo, null, new Properties()), false);

        assertThat(capture.expectedLog()).as("the run returned lines and findings").hasSizeGreaterThan(BOTH_MODULES_FINDINGS.size());
        assertThat(entries).containsExactlyElementsOf(capture.expectedLog());
    }

    // ---- T2 / F6: identical declared roots are one root, each file once

    @Test
    void f6_sourceDirectoryEqualToTestSourceDirectory_isOneRoot_andEachFileIsExaminedOnce() throws Exception {
        var biz = module("biz", "mode = \"business\"\n");

        run(lint(biz, biz), true);

        // A directory declared as main and test is a main root: JBCT-IO-02 judges it (#2527)
        assertThat(findings()).containsExactlyInAnyOrder(IO_02 + "@biz", RET_03 + "@biz", NAM_07 + "@biz");
        assertThat(count(String.join("\n", logs), "root=" + root(biz))).isEqualTo(1);
        assertThat(logs).anyMatch(line -> line.contains("root=" + root(biz)) && line.contains("1 files; lint: 1 linted"));
    }

    // ---- T4: no compliance pass when no root ran a rule; counts exclude skipped files

    @Test
    void t4_noRootRanARule_lintCountsNothingExamined_andCheckSaysItIsNotAPass() throws Exception {
        var infra = module("infra", "mode = \"format-only\"\n");
        var off = module("off", "mode = \"disabled\"\n");

        var linted = text(run(lint(infra, off), true));

        assertThat(linted).contains(NOTHING_LINTED + root(infra) + " (mode format-only skips it)").contains("lint: 0 linted, 1 skipped by mode");
        assertThat(linted).contains("root=" + root(off) + " basePackage=org.acme.off: 1 files; lint: 0 linted, 1 skipped by mode");
        var disabledOnly = text(run(wire(new CheckMojo(), off, off, new Properties()), false));

        assertThat(disabledOnly).contains("Nothing was format-checked: " + root(off) + " (mode disabled skips it)")
                                .contains(NOTHING_LINTED + root(off) + " (mode disabled skips it)")
                                .doesNotContain("passed");
        run(wire(new FormatMojo(), infra, infra, new Properties()), false);
        var formatOnly = text(run(wire(new CheckMojo(), infra, infra, new Properties()), false));

        assertThat(formatOnly).contains("format: 1 unchanged")
                              .contains(NOTHING_LINTED + root(infra) + " (mode format-only skips it)")
                              .doesNotContain("passed");
    }

    /// N3: a root that was only formatted has no lint line of its own to claim: `process` over a format-only root prints
    /// the formatted count, `Nothing was linted`, and no `file(s) linted` and no `Findings` line.
    @Test
    void t4_process_overAFormatOnlyRoot_printsNoLintedLine() throws Exception {
        var infra = module("infra", "mode = \"format-only\"\n");
        var text = text(run(wire(new ProcessMojo(), infra, infra, new Properties()), false));

        assertThat(logs).containsAll(capture.texts(Level.INFO)).contains("Processing 1 Java file(s)");
        assertThat(text).contains("1 file(s) skipped by mode: " + root(infra) + " (mode format-only)")
                        .doesNotContain("file(s) linted")
                        .doesNotContain("Findings:");
    }

    @Test
    void t4_oneRootRanARule_countsExcludeTheSkippedRootsFiles_inEveryGoal() throws Exception {
        var biz = module("biz", "mode = \"business\"\n");
        var off = module("off", "mode = \"disabled\"\n");
        var skipped = "root=" + root(off) + " basePackage=org.acme.off: 1 files;";
        var lintSkipped = "root=" + root(off) + " basePackage=org.acme.off: 1 files; lint: 0 linted, 1 skipped by mode";

        assertThat(text(run(lint(biz, off), true))).contains("1 files; lint: 1 linted").contains(lintSkipped).doesNotContain(NOTHING_LINTED);
        assertThat(text(run(wire(new ProcessMojo(), biz, off, new Properties()), true))).contains("Processing 1 Java file(s)").contains(skipped).contains("1 skipped by mode");
        assertThat(text(run(wire(new FormatMojo(), biz, off, new Properties()), true))).contains("Formatting 1 Java file(s)").contains(skipped).contains("1 skipped by mode");
        assertThat(text(run(wire(new FormatCheckMojo(), biz, off, new Properties()), true))).contains("Checking format of 1 Java file(s)").contains(skipped).contains("1 skipped by mode");
        assertThat(text(run(wire(new CheckMojo(), biz, off, new Properties()), true))).contains("Running JBCT check on 1 Java file(s)").contains("format: ").contains("1 files; lint: 1 linted").contains(lintSkipped);
    }

    // ---- T5: the summary line per mode with where it came from, in every goal; one line per root

    @Test
    void t5_summaryLineNamesTheModeAndWhereItCameFrom_inEveryGoal() throws Exception {
        var biz = module("biz", "mode = \"business\"\n");
        var plain = Files.createDirectories(tempDir.resolve("plain/src/main/java/org/acme"));

        Files.writeString(plain.resolve("A.java"), "package org.acme;\n\npublic class A {}\n");
        var plainRoot = tempDir.resolve("plain/src/main/java");
        var toml = root(biz.getParent().getParent().getParent().resolve("jbct.toml"));

        for (var goal : goals(biz, new Properties())) {
            var text = text(run(goal, false));

            assertThat(text).as(goal.getClass().getSimpleName() + " toml").contains("mode=business (from " + toml + ") root=" + root(biz));
            assertThat(count(text, "root=" + root(biz))).as(goal.getClass().getSimpleName() + " one line").isEqualTo(1);
        }
        var override = new Properties();

        override.setProperty(MODE, "infrastructure");
        for (var goal : goals(biz, override)) {
            assertThat(text(run(goal, false))).as(goal.getClass().getSimpleName() + " override").contains("mode=infrastructure (from -Djbct.mode)");
        }
        for (var goal : goals(plainRoot, new Properties())) {
            assertThat(text(run(goal, false))).as(goal.getClass().getSimpleName() + " default").contains("mode=business (default) root=");
        }
    }

    private List<AbstractJbctMojo> goals(Path main, Properties userProperties) {
        return List.of(wire(new LintMojo(), main, main, userProperties),
                       wire(new CheckMojo(), main, main, userProperties),
                       wire(new ScoreMojo(), main, main, userProperties),
                       wire(new ProcessMojo(), main, main, userProperties),
                       wire(new FormatMojo(), main, main, userProperties),
                       wire(new FormatCheckMojo(), main, main, userProperties));
    }

    // ---- T6: failOnWarning in the root's toml fails the goal

    @Test
    void t6_failOnWarningInTheRootsToml_failsTheGoal() throws Exception {
        var strict = module("strict", "mode = \"infrastructure\"\nfailOnWarning = true\n[lint.rules]\nJBCT-RET-03 = \"warning\"\n");
        var lenient = module("lenient", "mode = \"infrastructure\"\n[lint.rules]\nJBCT-RET-03 = \"warning\"\n");

        assertThat(run(lint(lenient, lenient), false)).isEmpty();
        assertThat(run(lint(strict, strict), false)).isPresent();
    }

    // ---- T7: the failure message names the root and the count per root

    @Test
    void t7_theFailureMessageNamesEachFailingRootWithItsCount() throws Exception {
        var biz = module("biz", "mode = \"business\"\n");
        var infra = module("infra", "mode = \"infrastructure\"\n");

        for (var goal : List.of(lint(biz, infra),
                                  wire(new CheckMojo(), biz, infra, new Properties()),
                                  wire(new ProcessMojo(), biz, infra, new Properties()))) {
            var outcome = run(goal, true);

            assertThat(outcome).as(goal.getClass().getSimpleName()).isPresent();
            assertThat(outcome.get().getMessage()).contains(root(biz) + ": 1 error(s), 2 warning(s)")
                                                   .contains(root(infra) + ": 1 error(s), 0 warning(s)");
        }
    }

    // ---- #4336: jbct.threads

    private List<AbstractJbctMojo> everyGoal(Path main) {
        return Stream.of(new CheckMojo(), new LintMojo(), new ScoreMojo(), new FormatCheckMojo(), new FormatMojo(), new ProcessMojo())
                     .<AbstractJbctMojo>map(mojo -> wire(mojo, main, null, new Properties()))
                     .toList();
    }

    @Test
    void threads_belowOne_isRefusedByEveryGoal() throws Exception {
        bothModules();

        for (var mojo : everyGoal(repo)) {
            var name = mojo.getClass().getSimpleName();

            mojo.threads = 0;
            var outcome = run(mojo, false);

            assertThat(outcome).as(name).containsInstanceOf(MojoExecutionException.class);
            assertThat(outcome.get().getMessage()).as(name).contains("-Djbct.threads must be at least 1, not 0");
        }
    }

    @Test
    void threads_setOrUnset_reachesTheInvocationOfEveryGoal() throws Exception {
        bothModules();

        for (var mojo : everyGoal(repo)) {
            var name = mojo.getClass().getSimpleName();
            var seen = new ArrayList<Threads>();

            mojo.performer = (plan, invocation) -> recordThreads(seen, plan, invocation);
            attempt(mojo);
            mojo.threads = 7;
            attempt(mojo);

            assertThat(seen).as(name).containsExactly(Threads.byDefault(), new Threads(7));
        }
    }

    private static Result<RunResult> recordThreads(List<Threads> seen, RootPlan plan, Invocation invocation) {
        seen.add(invocation.threads());

        return LintRun.lintRun(plan).perform(invocation);
    }
}
