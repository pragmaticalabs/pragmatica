package org.pragmatica.jbct.lint.cst;

import java.nio.file.Path;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.pragmatica.jbct.config.JbctMode;
import org.pragmatica.jbct.format.FormatterConfig;
import org.pragmatica.jbct.format.flow.FlowFormatter;
import org.pragmatica.jbct.lint.Diagnostic;
import org.pragmatica.jbct.lint.DiagnosticSeverity;
import org.pragmatica.jbct.lint.LintContext;
import org.pragmatica.jbct.lint.cst.rules.ResourceQualifiers;
import org.pragmatica.jbct.lint.layer.LayerCoverage;
import org.pragmatica.jbct.lint.cst.RootResolver.ResolvedRoot;
import org.pragmatica.jbct.lint.cst.RootResolver.RootPlan;
import org.pragmatica.jbct.lint.cst.RunOutcome.Command;
import org.pragmatica.jbct.lint.cst.RunOutcome.FileResult;
import org.pragmatica.jbct.lint.cst.RunOutcome.FormatAction;
import org.pragmatica.jbct.lint.cst.RunOutcome.FormatOutcome;
import org.pragmatica.jbct.lint.cst.RunOutcome.LintOutcome;
import org.pragmatica.jbct.lint.cst.RunOutcome.Invocation;
import org.pragmatica.jbct.lint.cst.RunOutcome.Linted;
import org.pragmatica.jbct.lint.cst.RunOutcome.ParseFailed;
import org.pragmatica.jbct.lint.cst.RunOutcome.ReadFailed;
import org.pragmatica.jbct.lint.cst.RunOutcome.Rewritten;
import org.pragmatica.jbct.lint.cst.RunOutcome.RootResult;
import org.pragmatica.jbct.lint.cst.RunOutcome.RunResult;
import org.pragmatica.jbct.lint.cst.RunOutcome.SkippedByMode;
import org.pragmatica.jbct.lint.cst.RunOutcome.Tally;
import org.pragmatica.jbct.lint.cst.RunOutcome.Threads;
import org.pragmatica.jbct.lint.cst.RunOutcome.Totals;
import org.pragmatica.jbct.lint.cst.RunOutcome.Unchanged;
import org.pragmatica.jbct.lint.cst.RunOutcome.Level;
import org.pragmatica.jbct.lint.cst.RunOutcome.Line;
import org.pragmatica.jbct.lint.cst.RunOutcome.Verdict;
import org.pragmatica.jbct.lint.cst.RunOutcome.Withheld;
import org.pragmatica.jbct.lint.cst.RunOutcome.WouldChange;
import org.pragmatica.jbct.lint.cst.RunOutcome.Refused;
import org.pragmatica.jbct.lint.cst.RunOutcome.WriteFailed;
import org.pragmatica.jbct.parser.Cursor;
import org.pragmatica.jbct.parser.Java25Parser;
import org.pragmatica.jbct.score.ScoreResult;
import org.pragmatica.jbct.shared.SourceFile;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;

import static org.pragmatica.lang.Result.success;


/// One lint run over the roots of a [RootPlan] (#2525).
///
/// A run holds one group per resolved root: the root, its mode and lint context, whether it is a test root, and the
/// run rules its mode leaves on. [#perform] acts once on every distinct file of the plan ([FileAction]) and reports
/// what was recorded: one tally per root and asked activity, the findings, the verdict and the lines to print.
///
/// **Finish discipline:** [#perform] is single-shot. A second call fails with [LintRunError.General#RUN_FINISHED]:
/// the result was already handed out.
///
/// **Thread Safety:** a run is performed once, from one thread. It acts on its files on the threads the invocation gives
/// ([RunOutcome.Threads]), each file on one of them, and joins the results in list order ([FileWorkers]). The files share
/// the parser, the linters and the formatters, which hold no state of a file, and the lock-guarded line index cache of
/// [Cursor].
public final class LintRun {
    private static final String ANNOTATION_DECLARATION = "@interface";

    static final String FORMAT_ONLY_NOTE = "format only, no rule run";
    static final String DISABLED_NOTE = "skipped, no format, no rule run";
    static final String INFRASTRUCTURE_NOTE = "structure checks off";

    private static final Function<FormatterConfig, BiFunction<Cursor, SourceFile, Result<SourceFile>>> DEFAULT_FORMATTERS = config -> FlowFormatter.flowFormatter(config)::formatParsed;

    private final List<Group> groups;
    private final Function<String, Result<Cursor>> parser;
    private final Function<FormatterConfig, BiFunction<Cursor, SourceFile, Result<SourceFile>>> formatters;
    private final AtomicBoolean finished = new AtomicBoolean();
    private final int uncollectedTestFiles;
    private final List<StructureRules.Entry> structure;

    private LintRun(List<Group> groups,
                    Function<String, Result<Cursor>> parser,
                    Function<FormatterConfig, BiFunction<Cursor, SourceFile, Result<SourceFile>>> formatters,
                    int uncollectedTestFiles,
                    List<StructureRules.Entry> structure) {
        this.groups = groups;
        this.parser = parser;
        this.formatters = formatters;
        this.uncollectedTestFiles = uncollectedTestFiles;
        this.structure = structure;
    }

    private static List<Group> ordered(Stream<Group> groups) {
        return groups.sorted(Comparator.comparing(group -> group.path()
                                                                .toString()))
                     .toList();
    }

    /// A run over the roots a [RootResolver] decided: each root keeps the config, mode and provenance the resolver
    /// gave it, and [#perform] reports per-root counts and the verdict.
    public static LintRun lintRun(RootPlan plan) {
        return lintRun(plan, new Java25Parser()::parse);
    }

    /// A run over a plan with the given parser: the seam through which a test counts the parses of [#perform].
    static LintRun lintRun(RootPlan plan, Function<String, Result<Cursor>> parser) {
        return lintRun(plan, parser, List.of());
    }

    /// A run over a plan whose every root also runs `extraRules` at run end: the seam through which a test reads what
    /// the run hands a [RunRule].
    static LintRun lintRun(RootPlan plan, Function<String, Result<Cursor>> parser, List<RunRule> extraRules) {
        return lintRun(plan, parser, extraRules, StructureRules.ALL);
    }

    /// A run over a plan whose structure lines are those of `structure` rather than the registry: the seam through which
    /// a test pins a row the registry does not carry (a whole-root row).
    static LintRun lintRun(RootPlan plan,
                           Function<String, Result<Cursor>> parser,
                           List<RunRule> extraRules,
                           List<StructureRules.Entry> structure) {
        return lintRun(plan, parser, extraRules, structure, DEFAULT_FORMATTERS);
    }

    private static LintRun lintRun(RootPlan plan,
                                   Function<String, Result<Cursor>> parser,
                                   List<RunRule> extraRules,
                                   List<StructureRules.Entry> structure,
                                   Function<FormatterConfig, BiFunction<Cursor, SourceFile, Result<SourceFile>>> formatters) {
        var units = annotationUnits(plan.roots());
        var qualifiers = declared(units, ResourceQualifiers::declaredIn);
        var annotations = declared(units, ResourceQualifiers::annotationsDeclaredIn);

        return new LintRun(ordered(plan.roots()
                                       .stream()
                                       .map(root -> root.withContext(root.context()
                                                                         .withResourceQualifiers(qualifiers)
                                                                         .withDeclaredAnnotations(annotations)))
                                       .map(root -> Group.group(root,
                                                                Detail.detail(root, plan),
                                                                extraRules))),
                           parser,
                           formatters,
                           plan.uncollectedTestFiles(),
                           structure);
    }

    /// The business main sources of the run that may declare an annotation: they name one or the qualifier marker. A file
    /// that cannot be read or parsed declares none here (design-out): the run reads it again for its own actions and
    /// reports the failure there. The pre-pass parses with its own parser, outside the run's seam.
    private static List<Cursor> annotationUnits(List<ResolvedRoot> roots) {
        var parser = new Java25Parser();

        return roots.stream()
                    .filter(root -> !root.testRoot() && root.mode() == JbctMode.BUSINESS)
                    .flatMap(root -> TreeRoot.mainFiles(root).stream())
                    .flatMap(file -> SourceFile.sourceFile(file).stream())
                    .filter(LintRun::mayDeclareAnnotations)
                    .flatMap(file -> parser.parse(file.content())
                                           .stream())
                    .toList();
    }

    private static boolean mayDeclareAnnotations(SourceFile file) {
        return file.content()
                   .contains(ANNOTATION_DECLARATION) || file.content()
                                                            .contains(ResourceQualifiers.MARKER);
    }

    /// The names those sources declare, as `declaration` reads them (C-2527-SLICE).
    private static Set<String> declared(List<Cursor> units, Function<Cursor, Stream<String>> declaration) {
        return units.stream()
                    .flatMap(declaration)
                    .collect(Collectors.toUnmodifiableSet());
    }

    /// A run over a plan with the given parser and formatter: the seam through which a test makes the formatter refuse a file.
    static LintRun lintRun(RootPlan plan,
                           Function<String, Result<Cursor>> parser,
                           Function<FormatterConfig, BiFunction<Cursor, SourceFile, Result<SourceFile>>> formatters) {
        return lintRun(plan, parser, List.of(), StructureRules.ALL, formatters);
    }

    /// Perform every per-file action the invocation asks for, once per distinct file of the plan, each in its root's
    /// mode ([FileAction]), and report the recorded outcomes, one tally per root and asked activity, the findings and
    /// the verdict. Single-shot: a second call fails with
    /// [LintRunError.General#RUN_FINISHED].
    public Result<RunResult> perform(Invocation invocation) {
        return finished.compareAndSet(false, true)
               ? success(performed(invocation))
               : LintRunError.General.RUN_FINISHED.result();
    }

    private RunResult performed(Invocation invocation) {
        var activities = invocation.activities();
        var files = fileResults(activities, invocation.threads());
        var runs = groups.stream().map(group -> group.rootRun(activities, files)).toList();
        var roots = runs.stream().map(RootRun::root).toList();
        var score = RunScore.scoreOf(invocation, files);
        var refusals = refusals(activities);
        var verdict = verdict(invocation, activities, files, roots, score, refusals);
        var lines = RunLines.runLines(invocation,
                                      files,
                                      roots,
                                      verdict,
                                      structureLines(activities, files, refusals),
                                      uncollectedTestFiles,
                                      score).lines();

        return RunResult.runResult(files,
                                   roots,
                                   findings(invocation, files, runs),
                                   verdict,
                                   lines.before(),
                                   lines.after(),
                                   totals(activities, files),
                                   score);
    }

    /// The run totals: one tally per asked activity over every file of the run, and the files handed over.
    private static Totals totals(Activities activities, List<FileResult> files) {
        return Totals.totals(files.size(),
                             activities.lint()
                             ? Option.some(tallyOf(files.stream().map(FileResult::lint).toList(),
                                                   Linted.class))
                             : Option.none(),
                             activities.format() == FormatAction.NONE
                             ? Option.none()
                             : Option.some(tallyOf(files.stream().map(FileResult::format).toList(),
                                                   Rewritten.class)));
    }

    /// The structure lines of the run, printed before the per-file lines: the layer-coverage line of each root that
    /// linted a file, from the packages `perform` read; then, when the run linted, one ERROR line per refused root and
    /// the per-run coverage line of each structure rule of [StructureRules] (#2526, #2528), printed even when it judged no
    /// file.
    private List<Line> structureLines(Activities activities, List<FileResult> files, List<Cause> refusals) {
        return Stream.of(groups.stream().flatMap(group -> group.layerLine(files)
                                                               .stream()),
                         refusals.stream().map(refusal -> RunLines.refusalLine(refusal.message())),
                         activities.lint()
                         ? structure.stream()
                                    .map(rule -> RunLines.coverageLine(rule.ruleId(),
                                                                       judgedBy(rule, files),
                                                                       files.size()))
                         : Stream.<Line> empty())
                     .flatMap(lines -> lines)
                     .toList();
    }

    /// The refusal of every root that reads its base package and cannot use it; none when the run does not lint, since
    /// no TREE rule runs then.
    private List<Cause> refusals(Activities activities) {
        return activities.lint()
               ? groups.stream()
                       .flatMap(group -> group.detail()
                                              .root()
                                              .treeRefusal()
                                              .stream())
                       .toList()
               : List.of();
    }

    /// The files of the run a structure rule judged: linted, in a root whose mode runs the rule, which `[lint.rules]`
    /// leaves on and which has a tree when the rule reads one, and in a package `[lint] excludePackages` leaves in.
    private int judgedBy(StructureRules.Entry rule, List<FileResult> files) {
        return (int) groups.stream()
                           .filter(group -> group.judges(rule, files))
                           .flatMap(group -> group.mine(files)
                                                  .stream()
                                                  .filter(file -> file.lint() instanceof Linted)
                                                  .filter(file -> group.context()
                                                                       .shouldLint(file.packageName())))
                           .count();
    }

    /// One [FileResult] per distinct path of the plan: a path two roots both hold is acted on once, in the first root
    /// (in path order) that holds it. A run that writes files stays on one thread: when it dies on a file, no later file
    /// has been written.
    private List<FileResult> fileResults(Activities activities, Threads threads) {
        var actions = groups.stream()
                            .map(group -> FileAction.fileAction(group.detail().root(),
                                                                activities,
                                                                parser,
                                                                formatters))
                            .toList();
        var owners = actions.stream()
                            .flatMap(action -> action.root()
                                                     .files()
                                                     .stream()
                                                     .map(file -> Map.entry(file, action)))
                            .collect(Collectors.toMap(Map.Entry::getKey,
                                                      Map.Entry::getValue,
                                                      (first, _) -> first,
                                                      LinkedHashMap::new));
        var pending = List.copyOf(owners.entrySet());
        var progress = RunProgress.runProgress(pending.size());

        return FileWorkers.inOrder(pending,
                                   activities.format() == FormatAction.WRITE
                                   ? 1
                                   : threads.count(),
                                   owner -> progress.finished(owner.getValue().perform(owner.getKey())));
    }

    /// The release's `score` printed no finding: the diagnostics feed the score, not the output. The run knows the command, so
    /// a score run returns none and no front end needs a per-command condition.
    private static List<Diagnostic> findings(Invocation invocation, List<FileResult> files, List<RootRun> runs) {
        return invocation.command() == Command.SCORE
               ? List.of()
               : Stream.concat(files.stream().flatMap(LintRun::diagnosticsOf),
                               runs.stream().flatMap(run -> run.runFindings()
                                                               .stream()))
                       .toList();
    }

    private static Stream<Diagnostic> diagnosticsOf(FileResult file) {
        return file.lint() instanceof Linted(var diagnostics)
               ? diagnostics.stream()
               : Stream.empty();
    }

    /// NOTHING_COLLECTED when the plan holds no file; INCOMPLETE when a file was not read, not parsed or not written, or
    /// a root's TREE rules were refused (the refusal texts lead the failure, #2526); FINDINGS when a root fails (a score is failed by its density gate alone) or, under a format check (not a dry
    /// run), a file would change; CLEAN otherwise.
    private static Verdict verdict(Invocation invocation,
                                   Activities activities,
                                   List<FileResult> files,
                                   List<RootResult> roots,
                                   Option<ScoreResult> score,
                                   List<Cause> refusals) {
        var incomplete = files.stream().filter(LintRun::unfinished).count();
        var failing = invocation.command() == Command.SCORE
                      ? RunScore.breachOf(score, invocation.maxDensity()).isPresent()
                      : roots.stream().anyMatch(RootResult::fails);
        var wouldChange = activities.format() == FormatAction.CHECK
                          ? files.stream().filter(file -> file.format() instanceof WouldChange).count()
                          : 0;
        var crashes = RunLines.crashLines(files);

        return files.isEmpty()
               ? Verdict.nothingCollected()
               : !crashes.isEmpty()
                 ? Verdict.crashed(String.join("\n", crashes))
                 : incomplete > 0 || !refusals.isEmpty()
                   ? Verdict.incomplete(incompleteFailure(invocation, files, roots, score, refusals, incomplete))
                   : !failing && wouldChange == 0
                     ? Verdict.clean()
                     : Verdict.findings(RunLines.failureOf(invocation, files, roots, score));
    }

    private static String incompleteFailure(Invocation invocation,
                                            List<FileResult> files,
                                            List<RootResult> roots,
                                            Option<ScoreResult> score,
                                            List<Cause> refusals,
                                            long incomplete) {
        return Stream.concat(refusals.stream().map(Cause::message),
                             incomplete > 0
                             ? Stream.of(RunLines.failureOf(invocation, files, roots, score))
                             : Stream.<String> empty())
                     .collect(Collectors.joining("; "));
    }

    private static boolean unfinished(FileResult file) {
        return failed(file.lint()) || failed(file.format()) || file.format() instanceof WriteFailed || file.format() instanceof Refused;
    }

    private static boolean failed(LintOutcome outcome) {
        return outcome instanceof ReadFailed || outcome instanceof ParseFailed;
    }

    private static boolean failed(FormatOutcome outcome) {
        return outcome instanceof ReadFailed || outcome instanceof ParseFailed;
    }

    /// The count of recorded outcomes of one activity, slot by slot; `done` counts the activity's own success type.
    private static Tally tallyOf(List<?> outcomes, Class<?> done) {
        return Tally.tally(count(outcomes, done),
                           count(outcomes, Unchanged.class),
                           count(outcomes, WouldChange.class),
                           count(outcomes, Withheld.class),
                           count(outcomes, SkippedByMode.class),
                           count(outcomes, ReadFailed.class),
                           count(outcomes, ParseFailed.class),
                           count(outcomes, WriteFailed.class) + count(outcomes, Refused.class));
    }

    private static int count(List<?> outcomes, Class<?> kind) {
        return (int) outcomes.stream()
                             .filter(kind::isInstance)
                             .count();
    }

    /// What a plan-built group knows beyond the legacy root: the resolved root and the invocation facts.
    private record Detail(ResolvedRoot root, boolean failOnWarningFlag, String testRootRule) {
        static Detail detail(ResolvedRoot root, RootPlan plan) {
            return new Detail(root, plan.failOnWarning(), plan.testRootRule());
        }

        boolean failsOnWarning() {
            return failOnWarningFlag || root.config()
                                            .lint()
                                            .failOnWarning();
        }
    }

    /// What one root of the run came to and the run rules' findings it produced: evaluated once, read by the root's
    /// result and by the run's findings.
    private record RootRun(RootResult root, List<Diagnostic> runFindings) {
        static RootRun rootRun(RootResult root, List<Diagnostic> runFindings) {
            return new RootRun(root, runFindings);
        }
    }

    private record Group(Path path, LintContext context, boolean testRoot, List<RunRule> runRules, Detail detail) {
        static Group group(ResolvedRoot root, Detail detail, List<RunRule> extraRules) {
            return new Group(root.path(),
                             root.context(),
                             root.testRoot(),
                             Stream.concat(runRulesIn(CstLinter.rulesFor(root.context().mode())).stream(),
                                           extraRules.stream())
                                   .toList(),
                             detail);
        }

        /// Whether this root's files are judged by the structure rule `rule`: its mode runs the rule, `[lint.rules]` leaves
        /// it on, when the rule reads the base package the run gave the root a tree, and when it judges the whole root the
        /// run linted every main file of it.
        boolean judges(StructureRules.Entry rule, List<FileResult> all) {
            return (! rule.readsBasePackage() || context.tree()
                                                        .isPresent())
                   && context.isRuleEnabled(rule.ruleId())
                   && (!rule.wholeRoot() || rootFacts(mine(all)).complete())
                   && CstLinter.rulesFor(context.mode())
                               .stream()
                               .anyMatch(candidate -> candidate.ruleId()
                                                               .equals(rule.ruleId()));
        }

        private static List<RunRule> runRulesIn(List<LintRule> rules) {
            return rules.stream()
                        .filter(RunRule.class::isInstance)
                        .map(RunRule.class::cast)
                        .toList();
        }

        /// The run rules' findings over this root: each rule reads the [RootFacts] of the files this root linted, never
        /// another root's.
        List<Diagnostic> runFindings(List<FileResult> mine) {
            return runRules.isEmpty()
                   ? List.of()
                   : evaluated(rootFacts(mine));
        }

        private List<Diagnostic> evaluated(RootFacts facts) {
            return runRules.stream()
                           .filter(rule -> context.isRuleEnabled(rule.ruleId()))
                           .flatMap(rule -> rule.evaluate(facts))
                           .toList();
        }

        /// The facts of this root: its main files on disk (read only here, when a run rule or a whole-root structure line
        /// asks) and the facts of the files the run linted in it.
        private RootFacts rootFacts(List<FileResult> mine) {
            return RootFacts.rootFacts(path,
                                       context,
                                       testRoot
                                       ? List.of()
                                       : TreeRoot.mainFiles(detail.root()),
                                       mine.stream().flatMap(file -> file.facts()
                                                                         .stream()).toList());
        }

        /// The layer-coverage line of this root, from the packages its linted files declare; none when the root linted
        /// no file or its layers are not explicitly configured.
        Option<Line> layerLine(List<FileResult> all) {
            return Option.some(lintedPackages(all))
                         .filter(packages -> !packages.isEmpty())
                         .flatMap(packages -> LayerCoverage.coverageOfPackages(packages, context))
                         .map(coverage -> Line.line(Level.INFO,
                                                    coverage.render()));
        }

        private List<String> lintedPackages(List<FileResult> all) {
            return mine(all).stream()
                       .filter(file -> file.lint() instanceof Linted)
                       .map(FileResult::packageName)
                       .toList();
        }

        /// What this root of a performed run came to, from the recorded outcomes of its files.
        RootRun rootRun(Activities activities, List<FileResult> all) {
            var files = mine(all);
            var runFound = activities.lint()
                           ? runFindings(files)
                           : List.<Diagnostic> of();

            return RootRun.rootRun(rootResultOf(detail, activities, files, runFound), runFound);
        }

        List<FileResult> mine(List<FileResult> all) {
            return all.stream()
                      .filter(file -> file.root()
                                          .equals(path))
                      .toList();
        }

        private RootResult rootResultOf(Detail known,
                                        Activities activities,
                                        List<FileResult> files,
                                        List<Diagnostic> runFound) {
            var found = Stream.concat(files.stream().flatMap(LintRun::diagnosticsOf),
                                      runFound.stream()).toList();
            var errorCount = severityCount(found, DiagnosticSeverity.ERROR);
            var warningCount = severityCount(found, DiagnosticSeverity.WARNING);

            return RootResult.rootResult(path,
                                         context.mode(),
                                         known.root().modeSource(),
                                         context.basePackage(),
                                         testRoot,
                                         known.testRootRule(),
                                         files.size(),
                                         activities.lint()
                                         ? Option.some(tallyOf(files.stream().map(FileResult::lint).toList(),
                                                               Linted.class))
                                         : Option.none(),
                                         activities.format() == FormatAction.NONE
                                         ? Option.none()
                                         : Option.some(tallyOf(files.stream().map(FileResult::format).toList(),
                                                               Rewritten.class)),
                                         errorCount,
                                         warningCount,
                                         severityCount(found, DiagnosticSeverity.INFO),
                                         errorCount > 0 || warningCount > 0 && known.failsOnWarning());
        }

        private static int severityCount(List<Diagnostic> found, DiagnosticSeverity severity) {
            return (int) found.stream()
                              .filter(diagnostic -> diagnostic.severity() == severity)
                              .count();
        }
    }
}
