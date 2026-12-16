package org.pragmatica.scriptgate;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.MatchResult;
import java.util.regex.Pattern;

import org.pragmatica.lang.Result;
import org.pragmatica.testlogging.SourceWalk;


/// #3759 - the scan that enumerates every system property a JVM running under surefire/failsafe can read, and the declared set it is
/// held against. [DeclaredTestPropertiesTest] re-runs it on the whole repository, so the enumeration is regenerated on every run and
/// cannot decay the way a hand list does.
///
/// What counts as a read (Java sources under `src/test` and `src/main`, comments and text-block bodies blanked first):
/// - `System.getProperty(name...)`, `Boolean.getBoolean(name)`, `Integer.getInteger(name...)`, `Long.getLong(name...)`;
/// - `@EnabledIfSystemProperty(named = name...)` and `@DisabledIfSystemProperty(named = name...)`;
/// - a method reference to one of those (`System::getProperty`): the name is not in the text, so it is an [Unresolved] read;
/// - `System.getProperties()`: the whole table, reported by [#bulkReads] (no name to list);
/// - the prefix a `ConfigurationProvider` scans system properties for (`withSystemProperties("aether.")`), reported by [#prefixes].
///
/// `name` is a string literal or a constant. A constant is followed through `static final String NAME = ...;` (also an interface
/// constant) in the same file, then in the type a qualifier or a static import names, then in the one file that declares it; a
/// chain of constants is followed. A name the scan cannot pin to ONE string is an [Unresolved] read: it never passes silently, the
/// test classifies it by file.
///
/// Not a read, deliberately: `System.getenv`, a `Properties` object that is not the system's, a read inside a string, a comment or
/// a text block (generated source is another JVM's code).
sealed interface TestPropertyScan {
    /// Where a source file's reads count: a read in `src/main` is reachable from a test JVM whenever a test calls that code.
    enum Scope {
        MAIN("/src/main/"),
        TEST("/src/test/");
        private final String marker;
        Scope(String marker) {
            this.marker = marker;
        }
        boolean holds(String file) {
            return ("/" + file).contains(marker);
        }
    }

    /// A read the scan could not pin to one name: `where` is `file:line`, `token` what stood in the name position.
    record Unresolved(String file, int line, String token) {
        String where() {
            return file + ":" + line;
        }
    }

    /// Every name read in a scope with its `file:line` sites, and every read whose name could not be resolved.
    record Reads(Map<String, List<String>> named, List<Unresolved> unresolved) {}

    /// What one source file contributes: its constants, the types it declares, its static imports and its raw uses.
    record Facts(String file,
                 Map<String, String> constants,
                 Set<String> types,
                 Map<String, String> staticImports,
                 List<Use> reads,
                 List<Use> prefixes,
                 List<Use> bulk) {}

    /// `token` is a string literal with its quotes, a constant reference (`A.B.NAME`), or empty for a method reference.
    record Use(int line, String token) {}

    /// Every source file's [Facts] and the files declaring each simple type name.
    record Index(Map<String, Facts> byFile, Map<String, List<String>> filesByType) {
        static Index index(List<Facts> facts) {
            var byFile = new TreeMap<String, Facts>();
            var filesByType = new HashMap<String, List<String>>();

            for (var file : facts) {
                byFile.put(file.file(), file);
                file.types()
                    .forEach(type -> filesByType.computeIfAbsent(type,
                                                                 key -> new ArrayList<>())
                                                .add(file.file()));
            }

            return new Index(byFile, filesByType);
        }
    }

    String LITERAL = "\"(?:[^\"\\\\\\n]|\\\\.)*\"";
    String REFERENCE = "[A-Za-z_][\\w.]*";
    String NAME = "(" + LITERAL + "|" + REFERENCE + ")";

    Pattern READ = Pattern.compile("\\b(?:System\\s*\\.\\s*getProperty|Boolean\\s*\\.\\s*getBoolean|Integer\\s*\\.\\s*getInteger|Long\\s*\\.\\s*getLong)\\s*\\(\\s*" + NAME);

    Pattern ANNOTATION = Pattern.compile("@(?:Enabled|Disabled)IfSystemProperty\\s*\\(\\s*named\\s*=\\s*" + NAME);

    Pattern METHOD_REFERENCE = Pattern.compile("\\b(?:System|Boolean|Integer|Long)::get(?:Property|Boolean|Integer|Long)\\b");

    Pattern BULK = Pattern.compile("\\bSystem\\s*(?:\\.\\s*getProperties\\s*\\(|::\\s*getProperties\\b)");
    Pattern PREFIX = Pattern.compile("\\b(?:withSystemProperties|systemPropertyConfigSource)\\s*\\(\\s*" + NAME);
    Pattern CONSTANT = Pattern.compile("\\bString\\s+(\\w+)\\s*=\\s*" + NAME + "\\s*;");
    Pattern TYPE = Pattern.compile("\\b(?:class|interface|record|enum)\\s+(\\w+)");
    Pattern STATIC_IMPORT = Pattern.compile("\\bimport\\s+static\\s+[\\w.]*?(\\w+)\\.(\\w+)\\s*;");
    int MAX_CHAIN = 6;

    /// The index of every `.java` file under `root` that sits in a `src/main` or `src/test` tree.
    static Index scan(Path root) {
        return Result.lift(() -> SourceWalk.files(root))
                     .map(paths -> indexOf(root, paths))
                     .unwrap();
    }

    private static Index indexOf(Path root, List<Path> paths) {
        var facts = new ArrayList<Facts>();

        for (var path : paths) {
            var relative = root.relativize(path).toString().replace('\\', '/');

            if (relative.endsWith(".java") && (Scope.MAIN.holds(relative) || Scope.TEST.holds(relative))) {
                facts.add(facts(relative, read(path)));
            }
        }

        return Index.index(facts);
    }

    private static String read(Path path) {
        return Result.lift(() -> Files.readString(path)).unwrap();
    }

    /// The facts of one file; `source` is the raw text.
    static Facts facts(String file, String source) {
        var code = codeView(source);
        var masked = maskLiterals(code);
        var constants = new HashMap<String, String>();
        var types = new HashSet<String>();
        var staticImports = new HashMap<String, String>();

        matches(CONSTANT, code).forEach(match -> constants.put(match.group(1), match.group(2)));
        matches(TYPE, code).forEach(match -> types.add(match.group(1)));
        matches(STATIC_IMPORT, code).forEach(match -> staticImports.put(match.group(2), match.group(1)));
        var reads = new ArrayList<Use>();

        uses(READ, code, masked, reads);
        uses(ANNOTATION, code, masked, reads);
        matches(METHOD_REFERENCE, code).stream()
               .filter(match -> inCode(masked,
                                       match.start()))
               .forEach(match -> reads.add(new Use(lineOf(code,
                                                          match.start()),
                                                   "")));
        var prefixes = new ArrayList<Use>();

        uses(PREFIX, code, masked, prefixes);
        var bulk = new ArrayList<Use>();

        matches(BULK, code).stream()
               .filter(match -> inCode(masked,
                                       match.start()))
               .forEach(match -> bulk.add(new Use(lineOf(code,
                                                         match.start()),
                                                  "")));

        return new Facts(file, constants, types, staticImports, reads, prefixes, bulk);
    }

    /// Every name read in `scope`, resolved where it can be.
    static Reads reads(Index index, Scope scope) {
        var named = new TreeMap<String, List<String>>();
        var unresolved = new ArrayList<Unresolved>();

        for (var facts : index.byFile().values()) {
            if (scope.holds(facts.file())) {
                facts.reads().forEach(use -> classify(index, facts, use, named, unresolved));
            }
        }

        return new Reads(named, unresolved);
    }

    /// Every prefix literal a `ConfigurationProvider` is told to scan system properties for, and the unresolved prefix arguments.
    static Reads prefixes(Index index) {
        var named = new TreeMap<String, List<String>>();
        var unresolved = new ArrayList<Unresolved>();

        for (var facts : index.byFile().values()) {
            facts.prefixes().forEach(use -> classify(index, facts, use, named, unresolved));
        }

        return new Reads(named, unresolved);
    }

    /// The `file:line` of every read of the WHOLE system property table (`System.getProperties()`): it reads names nobody can list.
    static List<String> bulkReads(Index index) {
        var sites = new ArrayList<String>();

        for (var facts : index.byFile().values()) {
            facts.bulk().forEach(use -> sites.add(facts.file() + ":" + use.line()));
        }

        return sites;
    }

    /// The names a scope reads that are neither `declared` nor `exempt`, with their first site.
    static Map<String, String> undeclared(Index index, Scope scope, Set<String> declared, Set<String> exempt) {
        var missing = new TreeMap<String, String>();

        reads(index, scope).named()
             .forEach((name, sites) -> {
                          if (!declared.contains(name) && !exempt.contains(name)) {
                              missing.put(name,
                                          sites.getFirst());
                          }
                      });

        return missing;
    }

    /// Names declared for the test JVMs by every `pom.xml` in `poms` (path to text): a child of a `<systemPropertyVariables>`
    /// element, or a `-Dname=` in an `<...argLine>` element. XML comments are removed first.
    static Set<String> declared(Map<String, String> poms) {
        var declared = new TreeSet<String>();

        poms.values().forEach(pom -> declared.addAll(declaredIn(withoutComments(pom))));

        return declared;
    }

    /// The inner text of every `<systemPropertyVariables>` block of one pom, in document order.
    static List<String> blocks(String pom) {
        return matches(Pattern.compile("<systemPropertyVariables>(.*?)</systemPropertyVariables>",
                                       Pattern.DOTALL),
                       withoutComments(pom)).stream()
                      .map(block -> block.group(1))
                      .toList();
    }

    private static Set<String> declaredIn(String pom) {
        var names = new TreeSet<String>();

        for (var block : blocks(pom)) {
            names.addAll(children(block));
        }

        for (var argLine : matches(Pattern.compile("<([\\w.\\-]*[aA]rgLine)>([^<]*)</\\1>"), withoutComments(pom))) {
            matches(Pattern.compile("-D([\\w.\\-]+)="), argLine.group(2)).forEach(flag -> names.add(flag.group(1)));
        }

        return names;
    }

    /// The element names directly opened in `block` (a block's entries are flat).
    static List<String> children(String block) {
        return matches(Pattern.compile("<([\\w.\\-]+)>"),
                       block).stream()
                      .map(match -> match.group(1))
                      .toList();
    }

    private static String withoutComments(String xml) {
        return xml.replaceAll("(?s)<!--.*?-->", "");
    }

    private static void classify(Index index,
                                 Facts from,
                                 Use use,
                                 Map<String, List<String>> named,
                                 List<Unresolved> unresolved) {
        var names = use.token().isEmpty()
                    ? Set.<String> of()
                    : resolve(index, from, use.token(), 0);

        if (names.size() == 1) {
            named.computeIfAbsent(names.iterator().next(),
                                  key -> new ArrayList<>()).add(from.file() + ":" + use.line());
        } else {
            unresolved.add(new Unresolved(from.file(), use.line(), use.token()));
        }
    }

    /// The strings `token` can denote: one when it resolves, none when it cannot, several when the constant is ambiguous.
    private static Set<String> resolve(Index index, Facts from, String token, int depth) {
        if (token.startsWith("\"")) {
            return Set.of(token.substring(1, token.length() - 1));
        }

        if (depth > MAX_CHAIN) {
            return Set.of();
        }

        var dot = token.lastIndexOf('.');
        var name = token.substring(dot + 1);
        var holders = dot < 0
                      ? unqualifiedHolders(index, from, name)
                      : typeHolders(index, token.substring(0, dot));
        var values = new HashSet<String>();

        for (var holder : holders) {
            var raw = holder.constants().get(name);

            if (raw != null) {
                values.addAll(resolve(index, holder, raw, depth + 1));
            }
        }

        return values;
    }

    private static List<Facts> unqualifiedHolders(Index index, Facts from, String name) {
        if (from.constants().containsKey(name)) {
            return List.of(from);
        }

        var imported = from.staticImports().get(name);

        if (imported != null) {
            return typeHolders(index, imported);
        }

        var declaring = index.byFile().values().stream().filter(facts -> facts.constants()
                                                                              .containsKey(name)).toList();

        return declaring.size() == 1
               ? declaring
               : List.of();
    }

    private static List<Facts> typeHolders(Index index, String qualifier) {
        var simple = qualifier.substring(qualifier.lastIndexOf('.') + 1);

        return index.filesByType()
                    .getOrDefault(simple,
                                  List.of())
                    .stream()
                    .map(index.byFile()::get)
                    .toList();
    }

    private static void uses(Pattern pattern, String code, String masked, List<Use> into) {
        matches(pattern, code).stream()
               .filter(match -> inCode(masked,
                                       match.start()))
               .forEach(match -> into.add(new Use(lineOf(code,
                                                         match.start()),
                                                  match.groupCount() > 0
                                                  ? match.group(match.groupCount())
                                                  : "")));
    }

    /// A match starts in code, not inside a string literal (the masked view blanks literal bodies, so a match starting there is a space).
    private static boolean inCode(String masked, int start) {
        return masked.charAt(start) != ' ';
    }

    /// `code` with the body of every string and character literal replaced by spaces (same length, quotes kept), so a read spelled
    /// inside a string is not mistaken for one. Text-block delimiters and their blanked bodies pass through.
    static String maskLiterals(String code) {
        var out = new StringBuilder(code.length());
        var i = 0;

        while (i < code.length()) {
            i = code.startsWith("\"\"\"", i)
                ? copy(code, i, 3, out)
                : maskedToken(code, i, out);
        }

        return out.toString();
    }

    private static int copy(String code, int from, int length, StringBuilder out) {
        out.append(code, from, from + length);

        return from + length;
    }

    private static int maskedToken(String code, int i, StringBuilder out) {
        var quote = code.charAt(i);

        if (quote != '"' && quote != '\'') {
            return copy(code, i, 1, out);
        }

        out.append(quote);
        var j = i + 1;

        while (j < code.length() && code.charAt(j) != quote && code.charAt(j) != '\n') {
            var width = code.charAt(j) == '\\' && j + 1 < code.length()
                        ? 2
                        : 1;

            out.append(" ".repeat(width));
            j += width;
        }

        return j < code.length() && code.charAt(j) == quote
               ? copy(code, j, 1, out)
               : j;
    }

    private static List<MatchResult> matches(Pattern pattern, String text) {
        return pattern.matcher(text)
                      .results()
                      .toList();
    }

    private static int lineOf(String text, int offset) {
        var line = 1;

        for (var i = 0; i < offset; i++) {
            if (text.charAt(i) == '\n') {
                line++;
            }
        }

        return line;
    }

    /// `source` with every comment and every text-block body replaced by spaces (newlines kept, so line numbers hold); string and
    /// character literals stay, because the name of a read is one.
    static String codeView(String source) {
        var out = new StringBuilder(source.length());
        var i = 0;

        while (i < source.length()) {
            i = next(source, i, out);
        }

        return out.toString();
    }

    /// Copies or blanks the token starting at `i`; returns the index after it.
    private static int next(String source, int i, StringBuilder out) {
        if (source.startsWith("//", i)) {
            return blank(source, i, source.indexOf('\n', i), out);
        }

        if (source.startsWith("/*", i)) {
            var end = source.indexOf("*/", i + 2);

            return blank(source,
                         i,
                         end < 0
                         ? source.length()
                         : end + 2,
                         out);
        }

        if (source.startsWith("\"\"\"", i)) {
            var end = textBlockEnd(source, i + 3);

            out.append("\"\"\"");
            blank(source,
                  i + 3,
                  end < 0
                  ? source.length()
                  : end,
                  out);

            return end < 0
                   ? source.length()
                   : closeTextBlock(end, out);
        }

        if (source.charAt(i) == '"' || source.charAt(i) == '\'') {
            return quoted(source, i, out);
        }

        out.append(source.charAt(i));

        return i + 1;
    }

    /// The index of the delimiter closing the text block whose body starts at `from`, or -1; a backslash escapes the next character.
    private static int textBlockEnd(String source, int from) {
        for (var i = from; i < source.length(); i++) {
            if (source.charAt(i) == '\\') {
                i++;
            } else if (source.startsWith("\"\"\"", i)) {
                return i;
            }
        }

        return -1;
    }

    /// Copies the closing delimiter at `end`, so it is not mistaken for the opening of another block; returns the index after it.
    private static int closeTextBlock(int end, StringBuilder out) {
        out.append("\"\"\"");

        return end + 3;
    }

    private static int blank(String source, int from, int to, StringBuilder out) {
        var end = to < 0
                  ? source.length()
                  : to;

        for (var i = from; i < end; i++) {
            out.append(source.charAt(i) == '\n'
                       ? '\n'
                       : ' ');
        }

        return end;
    }

    private static int quoted(String source, int start, StringBuilder out) {
        var quote = source.charAt(start);
        var i = start + 1;

        out.append(quote);
        while (i < source.length() && source.charAt(i) != quote && source.charAt(i) != '\n') {
            if (source.charAt(i) == '\\' && i + 1 < source.length()) {
                out.append(source.charAt(i++));
            }

            out.append(source.charAt(i++));
        }

        if (i < source.length() && source.charAt(i) == quote) {
            out.append(quote);
            i++;
        }

        return i;
    }

    record unused() implements TestPropertyScan {}
}
