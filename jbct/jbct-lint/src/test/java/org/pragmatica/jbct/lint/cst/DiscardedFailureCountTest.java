package org.pragmatica.jbct.lint.cst;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.management.ManagementFactory;
import java.lang.module.ModuleFinder;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.pragmatica.jbct.lint.Diagnostic;
import org.pragmatica.jbct.lint.LintContext;
import org.pragmatica.jbct.lint.cst.rules.CstDiscardedResultRule;
import org.pragmatica.jbct.lint.cst.rules.CstDiscardedResultRule.Options;
import org.pragmatica.jbct.lint.cst.rules.CstUnreadAllOfRule;
import org.pragmatica.jbct.lint.cst.rules.Learned;
import org.pragmatica.jbct.parser.Cursor;
import org.pragmatica.jbct.parser.Java25Parser;
import org.pragmatica.jbct.parser.RuleKind;
import org.pragmatica.jbct.shared.SourceFile;
import org.pragmatica.testlogging.SourceWalk;

import static org.junit.jupiter.api.Assertions.*;
import static org.pragmatica.jbct.parser.CstNodes.*;

/// The count behind #4548: runs the probes over every production source of the repository and prints hits per module,
/// a random sample and the lint time. A measurement, not a check: it runs only with `-Djbct.probe.count=true`.
@EnabledIfSystemProperty(named = "jbct.probe.count", matches = "true")
class DiscardedFailureCountTest {
    private static final long SEED = 20261226L;
    private static final int SAMPLE = 20;
    private static final int TIMED_PAIRS = 10;
    private static final Path REPOSITORY = Path.of("../..").toAbsolutePath().normalize();
    private static final Set<String> TODAY = Set.of("map", "flatMap", "filter", "recover", "fold", "onSuccess", "onFailure",
                                                    "onSuccessRun", "allOf", "anyOf", "async", "delay", "race", "or", "orElse",
                                                    "toResult", "mapToUnit", "mapError", "result", "onFailureRun");

    record Hit(String module, String file, int line, String ruleId, String snippet) {
        String key() {
            return ruleId + " " + file + ":" + line;
        }
    }

    record Names(Set<String> failing, Set<String> other) {}

    @Test
    void count() throws Exception {
        var sources = sources();
        assertTrue(sources.size() > 3000, () -> "only " + sources.size() + " files under " + REPOSITORY);

        var unparsed = ConcurrentHashMap.<Path>newKeySet();
        var indexNanos = new AtomicLong();
        var names = sources.parallelStream()
                           .map(source -> names(source, unparsed, indexNanos))
                           .toList();
        var failing = union(names, Names::failing);
        var other = union(names, Names::other);
        var repositoryOnly = minus(failing, other);
        var jdk = jdkMethodNames();
        var strict = minus(repositoryOnly, jdk);

        out("files " + sources.size() + " unparsed " + unparsed.size() + " " + unparsed.stream().limit(5).toList());
        out("names returning Result/Promise " + failing.size() + ", in every repository overload " + repositoryOnly.size()
            + ", also in no public java.base method " + strict.size() + "; index cpu ms " + indexNanos.get() / 1_000_000);

        var legacy = hits(sources, List.of(new CstDiscardedResultRule()));
        var legacyC = hits(sources, List.of(rule(Set.of(), true, false)));
        var ab = hits(sources, List.of(rule(strict, false, true), new CstUnreadAllOfRule(false)));
        var abc = hits(sources, List.of(rule(strict, true, true), new CstUnreadAllOfRule(true)));
        var withJdk = hits(sources, List.of(rule(repositoryOnly, true, true)));
        var withToday = hits(sources, List.of(rule(plus(strict, TODAY), true, true)));

        out("today's pattern: " + legacy.size() + ", under @Contract too: " + legacyC.size());
        table(ab, abc);
        out("RET-07 a+c with names java.base also has: " + withJdk.size() + "; with today's name list by bracket: " + withToday.size());
        out("top invisible names: " + byName(withJdk, abc));
        sample(abc, ab);
        timing(sources, strict);
    }

    /// One tab-separated row per hit: rule, probe (`c` = found only under `@Contract`), module, file, line, statement.
    @Test
    void list() throws Exception {
        var sources = sources();
        var names = sources.parallelStream()
                           .map(source -> names(source, ConcurrentHashMap.newKeySet(), new AtomicLong()))
                           .toList();
        var strict = minus(minus(union(names, Names::failing), union(names, Names::other)), jdkMethodNames());
        var visible = hits(sources, List.of(rule(strict, false, true), new CstUnreadAllOfRule(false))).stream()
                                                                                                      .map(Hit::key)
                                                                                                      .collect(Collectors.toSet());
        var all = hits(sources, List.of(rule(strict, true, true), new CstUnreadAllOfRule(true)));

        assertFalse(all.isEmpty());
        all.forEach(hit -> out("ROW\t" + String.join("\t", hit.ruleId(), probe(hit, visible), hit.module(), hit.file(),
                                                     String.valueOf(hit.line()), statement(hit))));
    }

    /// Counts against the judged table: how many wanted rows stay and how many false ones are left, one reason added at a
    /// time. A hit without a row in the table is printed, so that the table cannot go stale unseen.
    @Test
    void learned() throws Exception {
        var sources = sources();
        var names = sources.parallelStream()
                           .map(source -> names(source, ConcurrentHashMap.newKeySet(), new AtomicLong()))
                           .toList();
        var strict = minus(minus(union(names, Names::failing), union(names, Names::other)), jdkMethodNames());
        var wanted = judged();
        var enabled = new HashSet<Learned>();
        var before = judge("nothing learned", sources, strict, enabled, wanted);

        for (var reason : Learned.values()) {
            enabled.add(reason);
            var after = judge("+ " + reason, sources, strict, enabled, wanted);

            before.stream().filter(row -> !after.contains(row) && !row.startsWith("no")).forEach(row -> out("GONE " + row));
            before = after;
        }

        before.stream().filter(row -> row.startsWith("no") || row.startsWith("unlisted")).forEach(row -> out("LEFT " + row));
        assertTrue(before.size() < wanted.size());
    }

    private static List<String> judge(String title, List<Path> sources, Set<String> names, Set<Learned> learned, Map<String, String> wanted) {
        var rule = new CstDiscardedResultRule(Options.options(true, names, true).withLearned(learned));
        var rows = hits(sources, List.of(rule, new CstUnreadAllOfRule(true, learned))).stream()
                                                                                     .map(hit -> hit.file() + "\t" + statement(hit))
                                                                                     .map(key -> wanted.getOrDefault(key, "unlisted") + "\t" + key)
                                                                                     .toList();

        out("LEARNED " + title + ": " + rows.stream().collect(Collectors.groupingBy(row -> row.substring(0, row.indexOf('\t')),
                                                                                    TreeMap::new,
                                                                                    Collectors.counting())));
        return rows;
    }

    private static Map<String, String> judged() throws IOException {
        try (var table = DiscardedFailureCountTest.class.getResourceAsStream("/discarded-failures.tsv")) {
            return new String(table.readAllBytes(), StandardCharsets.UTF_8).lines()
                                                                         .skip(1)
                                                                         .map(line -> line.split("\t"))
                                                                         .collect(Collectors.toMap(row -> row[1] + "\t" + row[2],
                                                                                                   row -> row[3],
                                                                                                   (left, _) -> left));
        }
    }

    private static String probe(Hit hit, Set<String> visible) {
        if (!visible.contains(hit.key())) {
            return "c";
        }

        return hit.ruleId().endsWith("09") ? "b" : "a";
    }

    /// The source from the hit's line to the `;` that ends its statement, on one line.
    private static String statement(Hit hit) {
        var lines = read(REPOSITORY.resolve(hit.file())).lines().toList();
        var text = new StringBuilder();
        var depth = 0L;

        for (var line : lines.subList(hit.line() - 1, lines.size())) {
            text.append(line.strip()).append(' ');
            depth += line.chars().filter(c -> "([{".indexOf(c) >= 0).count() - line.chars().filter(c -> ")]}".indexOf(c) >= 0).count();
            if (depth <= 0 && line.replaceFirst("//.*", "").strip().endsWith(";")) {
                break;
            }
        }

        return text.toString().strip().replaceAll("\\s+", " ");
    }

    private static CstDiscardedResultRule rule(Set<String> names, boolean underContract, boolean byBracket) {
        return new CstDiscardedResultRule(Options.options(byBracket, names, underContract));
    }

    private static void table(List<Hit> ab, List<Hit> abc) {
        var rows = new TreeMap<String, long[]>();

        tally(rows, ab, 0);
        tally(rows, abc, 2);
        out("module | a RET-07 | b RET-09 | a+c RET-07 | b+c RET-09");
        rows.forEach((module, n) -> out(module + " | " + n[0] + " | " + n[1] + " | " + n[2] + " | " + n[3]));
        out("TOTAL | " + sum(rows, 0) + " | " + sum(rows, 1) + " | " + sum(rows, 2) + " | " + sum(rows, 3));
    }

    private static void tally(Map<String, long[]> rows, List<Hit> hits, int offset) {
        for (var hit : hits) {
            rows.computeIfAbsent(hit.module(), _ -> new long[4])[offset + (hit.ruleId().endsWith("09") ? 1 : 0)]++;
        }
    }

    private static long sum(Map<String, long[]> rows, int column) {
        return rows.values().stream().mapToLong(row -> row[column]).sum();
    }

    private static String byName(List<Hit> wide, List<Hit> narrow) {
        var known = narrow.stream().map(Hit::key).collect(Collectors.toSet());

        return wide.stream()
                   .filter(hit -> !known.contains(hit.key()))
                   .map(hit -> hit.snippet().lines().findFirst().orElse("").replaceAll("\\(.*", ""))
                   .map(head -> head.substring(head.lastIndexOf('.') + 1).strip())
                   .collect(Collectors.groupingBy(Function.identity(), Collectors.counting()))
                   .entrySet().stream()
                   .sorted(Map.Entry.<String, Long>comparingByValue().reversed())
                   .limit(15)
                   .toList()
                   .toString();
    }

    private static void sample(List<Hit> all, List<Hit> withoutContract) {
        var visible = withoutContract.stream().map(Hit::key).collect(Collectors.toSet());
        var shuffled = new ArrayList<>(all);

        Collections.shuffle(shuffled, new Random(SEED));
        out("sample of " + SAMPLE + ", seed " + SEED);
        shuffled.stream()
                .limit(SAMPLE)
                .forEach(hit -> out("## " + hit.key() + (visible.contains(hit.key()) ? "" : " [c]") + "\n" + hit.snippet()));
        out("every RET-09 hit");
        all.stream().filter(hit -> hit.ruleId().endsWith("09")).forEach(hit -> out(hit.key()));
    }

    /// Whole-repository lint (read, parse, every registered rule) without and with the probes and their name index, the
    /// order alternating; the first two pairs warm up.
    private static void timing(List<Path> sources, Set<String> names) {
        var before = CstLinter.fileRules(CstLinter.rulesFor(LintContext.defaultContext().mode()));
        var after = Stream.concat(before.stream().filter(rule -> !(rule instanceof CstDiscardedResultRule)),
                                  Stream.of(new NameIndexCost(), rule(names, true, true), new CstUnreadAllOfRule(true)))
                          .toList();

        for (var pair = 0; pair < TIMED_PAIRS; pair++) {
            var beforeFirst = pair % 2 == 0;
            var one = timed(sources, beforeFirst ? before : after);
            var two = timed(sources, beforeFirst ? after : before);
            var without = beforeFirst ? one : two;
            var with = beforeFirst ? two : one;

            out((pair < 2 ? "warm-up " : "pair ") + pair + " cpu ms before " + without + " after " + with
                + " growth % " + String.format("%.1f", 100.0 * (with - without) / without));
        }
    }

    /// Collects the file's method names as a rule, so that the timed run pays for the index the probe needs.
    private static final class NameIndexCost implements CstLintRule {
        @Override
        public String ruleId() {
            return "JBCT-RET-07";
        }

        @Override
        public Stream<Diagnostic> analyze(Cursor root, String source, LintContext ctx) {
            collect(root, new Names(new HashSet<>(), new HashSet<>()));
            return Stream.empty();
        }
    }

    private static long timed(List<Path> sources, List<CstLintRule> rules) {
        var nanos = sources.parallelStream().mapToLong(source -> cpuNanos(source, rules)).sum();

        return nanos / 1_000_000;
    }

    /// CPU time of the linting thread: wall time on a shared build host scattered by 25 percent between equal runs.
    private static long cpuNanos(Path source, List<CstLintRule> rules) {
        var threads = ManagementFactory.getThreadMXBean();
        var start = threads.getCurrentThreadCpuTime();

        assertNotNull(lint(source, rules));
        return threads.getCurrentThreadCpuTime() - start;
    }

    private static List<Hit> hits(List<Path> sources, List<CstLintRule> rules) {
        return sources.parallelStream()
                      .flatMap(source -> lint(source, rules).stream().map(found -> hit(source, found)))
                      .toList();
    }

    private static Hit hit(Path source, Diagnostic found) {
        var relative = REPOSITORY.relativize(source).toString();
        var lines = read(source).lines().toList();
        var from = Math.max(0, found.line() - 4);
        var snippet = String.join("\n", lines.subList(found.line() - 1, Math.min(lines.size(), found.line() + 5)));
        var above = String.join("\n", lines.subList(from, found.line() - 1));

        return new Hit(relative.substring(0, relative.indexOf("/src/main/java")), relative, found.line(), found.ruleId(),
                       found.ruleId().endsWith("07") ? snippet : above + "\n" + snippet);
    }

    private static List<Diagnostic> lint(Path source, List<CstLintRule> rules) {
        return CstLinter.cstLinter(LintContext.defaultContext(), rules)
                        .lint(SourceFile.sourceFile(source, read(source)))
                        .or(List.of());
    }

    private static Names names(Path source, Set<Path> unparsed, AtomicLong nanos) {
        var parsed = new Java25Parser().parse(read(source));
        var names = new Names(new HashSet<>(), new HashSet<>());
        var start = System.nanoTime();

        parsed.onFailure(_ -> unparsed.add(source))
              .onSuccess(root -> collect(root, names));
        nanos.addAndGet(System.nanoTime() - start);
        return names;
    }

    private static void collect(Cursor root, Names names) {
        findAll(root, node -> isRule(node, RuleKind.METHOD_DECL) || isRule(node, RuleKind.RECORD_COMP))
            .forEach(decl -> childByRule(decl, RuleKind.TYPE).onPresent(type -> addName(type, names)));
    }

    private static void addName(Cursor type, Names names) {
        var tokens = type.cst().tokens();
        var name = type.lastTokenIdx();

        do {
            name++;
        } while (tokens.isTrivia(name));

        var text = tokenText(type).replaceFirst("^(org\\.pragmatica\\.lang\\.)", "");
        var failing = (text.startsWith("Result<") || text.startsWith("Promise<")) && !text.endsWith("]");

        (failing ? names.failing() : names.other()).add(tokens.textAt(name).toString());
    }

    private static Set<String> jdkMethodNames() throws IOException {
        try (var module = ModuleFinder.ofSystem().find("java.base").orElseThrow().open();
             var classes = module.list()) {
            return classes.filter(path -> path.startsWith("java/") && path.endsWith(".class"))
                          .map(path -> path.substring(0, path.length() - 6).replace('/', '.'))
                          .flatMap(DiscardedFailureCountTest::publicMethodNames)
                          .collect(Collectors.toSet());
        }
    }

    private static Stream<String> publicMethodNames(String className) {
        try {
            return Arrays.stream(Class.forName(className, false, null).getMethods()).map(Method::getName);
        } catch (ClassNotFoundException | LinkageError _) {
            return Stream.empty();
        }
    }

    private static List<Path> sources() throws IOException {
        return SourceWalk.files(REPOSITORY)
                         .stream()
                         .filter(path -> path.toString().contains("/src/main/java/"))
                         .sorted()
                         .toList();
    }

    private static String read(Path source) {
        try {
            return Files.readString(source);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static Set<String> union(List<Names> names, Function<Names, Set<String>> part) {
        return names.stream().flatMap(entry -> part.apply(entry).stream()).collect(Collectors.toSet());
    }

    private static Set<String> minus(Set<String> from, Set<String> removed) {
        return from.stream().filter(name -> !removed.contains(name)).collect(Collectors.toSet());
    }

    private static Set<String> plus(Set<String> left, Set<String> right) {
        return Stream.concat(left.stream(), right.stream()).collect(Collectors.toSet());
    }

    private static void out(String line) {
        System.out.println(line.lines().map(text -> "PROBE " + text).collect(Collectors.joining("\n")));
    }
}
