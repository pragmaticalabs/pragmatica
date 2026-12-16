// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.lang;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/// Source scanner behind [CauseClientTextGuardTest] (#2108). It finds every Cause type whose `message()` embeds another
/// cause's text and reports the ones that neither implement `Cause.Wrapped` (directly or through a supertype) nor declare
/// `clientMessage()` themselves, because such a type hands its client the text of the cause it holds.
///
/// Two forms of embed are recognised:
///
/// - A-form: the body of a `String message()` method calls `.message()` on something other than `this`/`super`, references
///   `::message`, or calls `fromThrowable(` (a printed stack trace, or a concatenation of the cause it builds).
/// - B-form: the type stores a message component, and a construction site (`new T(..)`, `T.FACTORY.apply(..)`, the
///   type-named factory `T.t(..)`) builds it from an argument that calls `.message()` or references `::message`. Only a
///   type with a `String` component is judged this way: that component is where the embedded text is stored.
///
/// The scan works on source text only: comments and string/character literals are blanked first, types are found by
/// keyword and brace matching, and supertypes are resolved by simple name. A simple name that several types share is
/// treated as compliant when any of them is, so the scan can miss a violation behind a shared name; it never invents one.
final class CauseClientTextScanner {
    private static final Pattern TYPE_KEYWORD = Pattern.compile("(?<![\\w.@$])(record|class|interface|enum)\\s+([A-Za-z_$][\\w$]*)");
    private static final Pattern MESSAGE_METHOD = Pattern.compile("\\bString\\s+message\\s*\\(\\s*\\)\\s*(?:throws[^{;]*)?\\{");
    private static final Pattern CLIENT_MESSAGE_METHOD = Pattern.compile("\\bString\\s+clientMessage\\s*\\(\\s*\\)");
    private static final Pattern CLIENT_MESSAGE_COMPONENT = Pattern.compile("\\bclientMessage\\b");
    private static final Pattern SELF_MESSAGE = Pattern.compile("\\b(?:this|super)\\s*\\.\\s*message\\s*\\(\\s*\\)");
    private static final Pattern STRING_COMPONENT = Pattern.compile("\\bString\\s+\\w+");
    private static final Pattern RECEIVER_MESSAGE = Pattern.compile("([\\w$]+)\\s*(\\(\\s*\\))?\\s*\\.\\s*message\\s*\\(\\s*\\)");
    private static final Pattern TYPE_REFERENCE_MESSAGE = Pattern.compile("((?:[A-Z][\\w$]*\\s*\\.\\s*)*[A-Z][\\w$]*)\\s*::\\s*message\\b");
    private static final Pattern EMBED_TEXT = Pattern.compile("\\.\\s*message\\s*\\(\\s*\\)|::\\s*message\\b");
    private static final Pattern EMBED = Pattern.compile("\\.\\s*message\\s*\\(\\s*\\)|::\\s*message\\b|\\bfromThrowable\\s*\\(");
    private static final Pattern NEW_SITE = Pattern.compile("\\bnew\\s+((?:[\\w$]+\\s*\\.\\s*)*[\\w$]+)\\s*(?:<[^>()]*>)?\\s*\\(");
    private static final Pattern FACTORY_SITE = Pattern.compile("\\b((?:[\\w$]+\\s*\\.\\s*)*[\\w$]+)\\s*\\.\\s*FACTORY\\s*\\.\\s*apply\\s*\\(");
    private static final Pattern STATIC_SITE = Pattern.compile("\\b((?:[A-Z][\\w$]*\\s*\\.\\s*)*[A-Z][\\w$]*)\\s*\\.\\s*([a-z][\\w$]*)\\s*\\(");
    private static final Pattern PACKAGE = Pattern.compile("\\bpackage\\s+([\\w.\\s]+?)\\s*;");
    private static final Pattern IMPORT = Pattern.compile("\\bimport\\s+(?:static\\s+)?([\\w.\\s*]+?)\\s*;");
    private static final Pattern PERMITS = Pattern.compile("\\bpermits\\b.*", Pattern.DOTALL);
    private static final Set<String> SKIPPED_DIRECTORIES = Set.of("target", ".git", ".m2-local", "node_modules");
    private static final String CAUSE = "Cause";

    private CauseClientTextScanner() {}

    /// A type found in a source file. `ownText` is its body without the bodies of nested types.
    record TypeDecl(String file,
                    String qualifiedName,
                    String simpleName,
                    List<String> supertypes,
                    boolean declaresClientMessage,
                    boolean storesMessage,
                    List<String> messageBodies,
                    String components,
                    String ownText) {}

    /// One violation: a Cause type that embeds another cause's text and has no client text of its own.
    record Hit(String qualifiedName, String file, String form, String evidence) {}

    /// The result of one scan: the violations and the numbers that show the scan reached something.
    record Result(List<Hit> hits, int typeCount, int causeTypeCount, int messageBodyCount, int constructionSiteCount) {}

    /// Every `.java` file under `root` that is main source (a `src/main/java` path), keyed by path relative to `root`.
    static Map<String, String> readMainSources(Path root) throws IOException {
        var sources = new TreeMap<String, String>();

        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                var name = dir.getFileName() == null ? "" : dir.getFileName().toString();

                return SKIPPED_DIRECTORIES.contains(name) ? FileVisitResult.SKIP_SUBTREE : FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                var relative = root.relativize(file).toString().replace('\\', '/');

                if (relative.endsWith(".java") && relative.contains("src/main/java/")) {
                    sources.put(relative, Files.readString(file));
                }

                return FileVisitResult.CONTINUE;
            }
        });

        return sources;
    }

    static Result scan(Map<String, String> sources) {
        var stripped = new LinkedHashMap<String, String>();
        var types = new ArrayList<TypeDecl>();

        sources.forEach((file, text) -> stripped.put(file, strip(text)));
        stripped.forEach((file, text) -> parseRegion(file, text, 0, text.length(), "", types));

        var index = new Index(stripped, types);
        var causeTypes = types.stream().filter(index::isCause).toList();
        var hits = new ArrayList<Hit>();
        var messageBodies = 0;

        for (var type : causeTypes) {
            messageBodies += type.messageBodies().size();

            if (!index.isCompliant(type)) {
                hits.addAll(aForm(type, index));
            }
        }

        var sites = bForm(stripped, index, hits);

        return new Result(deduplicate(hits), types.size(), causeTypes.size(), messageBodies, sites);
    }

    private static List<Hit> deduplicate(List<Hit> hits) {
        var unique = new LinkedHashMap<String, Hit>();

        hits.forEach(hit -> unique.putIfAbsent(hit.qualifiedName() + "|" + hit.file() + "|" + hit.form(), hit));

        return List.copyOf(unique.values());
    }

    // ---- A-form

    private static List<Hit> aForm(TypeDecl type, Index index) {
        var scope = type.components() + ";" + type.ownText();

        return type.messageBodies()
                   .stream()
                   .map(body -> SELF_MESSAGE.matcher(body).replaceAll(""))
                   .map(body -> withoutValueEmbeds(body, scope, type.file(), index))
                   .filter(body -> EMBED.matcher(body).find())
                   .map(body -> new Hit(type.qualifiedName(), type.file(), "A", squeeze(body)))
                   .toList();
    }

    // ---- value receivers: `.message()` that is not a Cause's text

    /// Drops the `.message()` calls and `Type::message` references whose static type is a value, not a Cause (a server
    /// response record, a parser diagnostic): such text is data the type reports, not another cause's text it embeds. The
    /// receiver's type is read from a declaration in `scope` (a component, parameter, field, local, or an accessor method
    /// declared as `Type name()`), or from the element type of a `var` taken with `getFirst`/`getLast`/`get` from a
    /// declared `List<T>`. A receiver whose type cannot be read this way stays an embed, so the scan never hides one by guessing.
    private static String withoutValueEmbeds(String text, String scope, String file, Index index) {
        var withoutCalls = RECEIVER_MESSAGE.matcher(text)
                                           .replaceAll(match -> isValueReceiver(match.group(1), match.group(2) != null, scope, file, index)
                                                                ? ""
                                                                : Matcher.quoteReplacement(match.group()));

        return TYPE_REFERENCE_MESSAGE.matcher(withoutCalls)
                                     .replaceAll(match -> index.isValueType(lastSegment(typePath(match.group(1))), file)
                                                          ? ""
                                                          : Matcher.quoteReplacement(match.group()));
    }

    private static boolean isValueReceiver(String name, boolean call, String scope, String file, Index index) {
        var types = declaredTypes(name, call, scope);

        return !types.isEmpty() && types.stream().allMatch(type -> index.isValueType(type, file));
    }

    /// Simple names of the types `name` is declared with in `scope`; `var` stands for a declaration that could not be resolved.
    private static Set<String> declaredTypes(String name, boolean call, String scope) {
        var found = new TreeSet<String>();
        var declaration = declarationPattern(name, call).matcher(scope);

        while (declaration.find()) {
            found.add(lastSegment(declaration.group(1).replaceAll("\\s+", "")));
        }

        var inferred = Pattern.compile("\\bvar\\s+" + Pattern.quote(name) + "\\s*=\\s*([\\w$]+)\\s*\\.\\s*(?:getFirst|getLast|get)\\s*\\(")
                              .matcher(scope);

        while (!call && inferred.find()) {
            found.add(elementType(inferred.group(1), scope));
        }

        return found;
    }

    private static Pattern declarationPattern(String name, boolean call) {
        return Pattern.compile("(?<![\\w$.])((?:[\\w$]+\\s*\\.\\s*)*[A-Z][\\w$]*)\\s*(?:<([^<>;(){}]*(?:<[^<>]*>[^<>;(){}]*)*)>)?\\s+"
                               + Pattern.quote(name)
                               + "\\s*"
                               + (call ? "\\(" : "(?=[,;=)])"));
    }

    private static String elementType(String source, String scope) {
        var declaration = declarationPattern(source, false).matcher(scope);

        return declaration.find() && declaration.group(2) != null
               ? lastSegment(removeGenerics(splitTopLevel(declaration.group(2)).getFirst()).replaceAll("\\s+", ""))
               : "var";
    }

    // ---- B-form

    private static int bForm(Map<String, String> stripped, Index index, List<Hit> hits) {
        var sites = 0;

        for (var entry : stripped.entrySet()) {
            var text = entry.getValue();

            sites += siteHits(entry.getKey(), text, NEW_SITE, 1, -1, index, hits);
            sites += siteHits(entry.getKey(), text, FACTORY_SITE, 1, -1, index, hits);
            sites += siteHits(entry.getKey(), text, STATIC_SITE, 1, 2, index, hits);
        }

        return sites;
    }

    /// A construction site names its type by a (possibly dotted) path; the site counts when the path resolves to Cause types.
    private static int siteHits(String file, String text, Pattern pattern, int typeGroup, int factoryGroup, Index index, List<Hit> hits) {
        var matcher = pattern.matcher(text);
        var sites = 0;

        while (matcher.find()) {
            var path = typePath(matcher.group(typeGroup));
            var simple = path.substring(path.lastIndexOf('.') + 1);

            if (isTypeNamedFactory(matcher, simple, factoryGroup)) {
                var resolved = index.resolveSite(path, file);

                sites += resolved.isEmpty() ? 0 : 1;
                addSiteHit(file, text, matcher.end(), resolved, index, hits);
            }
        }

        return sites;
    }

    /// The dotted type path of a site without whitespace and without leading package segments (lower-case first letter).
    private static String typePath(String raw) {
        return raw.replaceAll("\\s+", "").replaceFirst("^(?:[a-z][\\w$]*\\.)+", "");
    }

    private static boolean isTypeNamedFactory(Matcher matcher, String typeName, int factoryGroup) {
        return factoryGroup < 0 || lowerFirst(typeName).equals(matcher.group(factoryGroup));
    }

    private static void addSiteHit(String file, String text, int argsStart, List<TypeDecl> resolved, Index index, List<Hit> hits) {
        var violating = resolved.stream().filter(TypeDecl::storesMessage).toList();

        if (violating.isEmpty() || violating.stream().anyMatch(index::isCompliant)) {
            return;
        }

        var arguments = balancedParentheses(text, argsStart - 1);

        if (EMBED_TEXT.matcher(withoutValueEmbeds(arguments, text, file, index)).find()) {
            violating.forEach(type -> hits.add(new Hit(type.qualifiedName(), file, "B", squeeze(arguments))));
        }
    }

    // ---- name resolution, cause closure and compliance

    /// Resolves simple names to declarations the way the compiler would see them, as far as text allows: a name declared
    /// in the same file wins; otherwise a candidate must be visible by package or import. A name nothing sees is unresolved.
    private static final class Index {
        private final Map<String, List<TypeDecl>> byName = new HashMap<>();
        private final Map<String, String> packages = new HashMap<>();
        private final Map<String, List<String>> imports = new HashMap<>();
        private final Map<TypeDecl, Boolean> causeMemo = new IdentityHashMap<>();
        private final Map<TypeDecl, Boolean> compliantMemo = new IdentityHashMap<>();

        Index(Map<String, String> stripped, List<TypeDecl> types) {
            types.forEach(type -> byName.computeIfAbsent(type.simpleName(), key -> new ArrayList<>()).add(type));
            stripped.forEach((file, text) -> {
                packages.put(file, firstGroup(PACKAGE, text));
                imports.put(file, allGroups(IMPORT, text));
            });
        }

        /// Candidates for a supertype name written in `file`: narrowed by visibility, every candidate when nothing is visible.
        List<TypeDecl> resolveSupertype(String name, String file) {
            var narrowed = narrow(byName.getOrDefault(name, List.of()), file);

            return narrowed.isEmpty() ? byName.getOrDefault(name, List.of()) : narrowed;
        }

        /// Cause types a construction site in `file` can mean by `path`; empty when the name is not a Cause type or not visible.
        List<TypeDecl> resolveSite(String path, String file) {
            var simple = path.substring(path.lastIndexOf('.') + 1);
            var all = byName.getOrDefault(simple, List.of());
            var qualified = all.stream().filter(type -> matchesPath(type, path)).toList();
            var narrowed = path.contains(".") && !qualified.isEmpty() ? qualified : narrow(all, file);

            return narrowed.stream().filter(this::isCause).toList();
        }

        private static boolean matchesPath(TypeDecl type, String path) {
            return type.qualifiedName().equals(path) || type.qualifiedName().endsWith("." + path);
        }

        private List<TypeDecl> narrow(List<TypeDecl> candidates, String file) {
            if (candidates.size() <= 1) {
                return candidates;
            }

            var same = candidates.stream().filter(type -> type.file().equals(file)).toList();

            return same.isEmpty() ? candidates.stream().filter(type -> visible(type, file)).toList() : same;
        }

        private boolean visible(TypeDecl type, String file) {
            var pkg = packages.getOrDefault(type.file(), "");
            var top = type.qualifiedName().contains(".") ? type.qualifiedName().substring(0, type.qualifiedName().indexOf('.')) : type.qualifiedName();
            var parent = type.qualifiedName().contains(".") ? type.qualifiedName().substring(0, type.qualifiedName().lastIndexOf('.')) : "";
            var fileImports = imports.getOrDefault(file, List.of());

            return (parent.isEmpty() && pkg.equals(packages.getOrDefault(file, null)))
                   || fileImports.contains(pkg + "." + type.qualifiedName())
                   || fileImports.contains(pkg + ".*") && parent.isEmpty()
                   || fileImports.contains(pkg + "." + top + ".*")
                   || !parent.isEmpty() && fileImports.contains(pkg + "." + parent + ".*");
        }

        /// A simple type name that is certainly not a Cause: declared in the repository with no Cause among its supertypes, or
        /// not declared there but imported by name (a library type; a repository Cause is always in the index).
        boolean isValueType(String name, String file) {
            var declared = narrow(byName.getOrDefault(name, List.of()), file);

            return !name.equals(CAUSE)
                   && (declared.isEmpty()
                       ? imports.getOrDefault(file, List.of()).stream().anyMatch(imported -> imported.endsWith("." + name))
                       : declared.stream().noneMatch(this::isCause));
        }

        boolean isCause(TypeDecl type) {
            var known = causeMemo.get(type);

            if (known != null) {
                return known;
            }

            causeMemo.put(type, false);

            var result = type.supertypes().contains(CAUSE)
                         || type.supertypes()
                                .stream()
                                .anyMatch(name -> resolveSupertype(name, type.file()).stream().anyMatch(this::isCause));

            causeMemo.put(type, result);

            return result;
        }

        /// A type is compliant when it, or a supertype (never `Cause` itself, whose default is the very thing the rule is
        /// about), declares `clientMessage()` or implements `Wrapped`.
        boolean isCompliant(TypeDecl type) {
            var known = compliantMemo.get(type);

            if (known != null) {
                return known;
            }

            compliantMemo.put(type, false);

            var result = type.declaresClientMessage()
                         || type.supertypes().contains("Wrapped")
                         || type.supertypes()
                                .stream()
                                .filter(name -> !name.equals(CAUSE))
                                .anyMatch(name -> resolveSupertype(name, type.file()).stream().anyMatch(this::isCompliant));

            compliantMemo.put(type, result);

            return result;
        }
    }

    private static String firstGroup(Pattern pattern, String text) {
        var matcher = pattern.matcher(text);

        return matcher.find() ? matcher.group(1).replaceAll("\\s+", "") : "";
    }

    private static List<String> allGroups(Pattern pattern, String text) {
        var matcher = pattern.matcher(text);
        var found = new ArrayList<String>();

        while (matcher.find()) {
            found.add(matcher.group(1).replaceAll("\\s+", ""));
        }

        return found;
    }

    // ---- source parsing

    private static void parseRegion(String file, String text, int from, int to, String prefix, List<TypeDecl> out) {
        var matcher = TYPE_KEYWORD.matcher(text);
        var position = from;

        while (position < to && matcher.find(position) && matcher.start() < to) {
            var header = parseHeader(text, matcher.end(2), to);

            if (header == null) {
                position = matcher.end();
                continue;
            }

            var name = matcher.group(2);
            var qualified = prefix.isEmpty() ? name : prefix + "." + name;
            var bodyStart = header.bodyStart();
            var bodyEnd = matchingBrace(text, bodyStart, to);
            var inner = new ArrayList<TypeDecl>();

            parseRegion(file, text, bodyStart + 1, bodyEnd, qualified, inner);
            out.add(declaration(file, qualified, name, header, ownText(text, bodyStart + 1, bodyEnd)));
            out.addAll(inner);
            position = bodyEnd + 1;
        }
    }

    private static TypeDecl declaration(String file, String qualified, String name, Header header, String own) {
        var messageBodies = messageBodies(own);
        var declaresClientMessage = CLIENT_MESSAGE_METHOD.matcher(own).find()
                                    || CLIENT_MESSAGE_COMPONENT.matcher(header.components()).find();

        var storesMessage = STRING_COMPONENT.matcher(header.components()).find();

        return new TypeDecl(file,
                            qualified,
                            name,
                            header.supertypes(),
                            declaresClientMessage,
                            storesMessage,
                            messageBodies,
                            header.components(),
                            own);
    }

    private static String ownText(String text, int start, int end) {
        var own = text.substring(start, end).toCharArray();

        blankNestedTypes(text, start, end, own);

        return new String(own);
    }

    /// Blanks every nested type declaration (keyword to closing brace) inside `[start, end)` of `text`, writing spaces into `own`.
    private static void blankNestedTypes(String text, int start, int end, char[] own) {
        var matcher = TYPE_KEYWORD.matcher(text);
        var position = start;

        while (position < end && matcher.find(position) && matcher.start() < end) {
            var header = parseHeader(text, matcher.end(2), end);

            if (header == null) {
                position = matcher.end();
                continue;
            }

            var close = matchingBrace(text, header.bodyStart(), end);

            Arrays.fill(own, matcher.start() - start, Math.min(close + 1, end) - start, ' ');
            position = close + 1;
        }
    }

    private static List<String> messageBodies(String own) {
        var bodies = new ArrayList<String>();
        var matcher = MESSAGE_METHOD.matcher(own);

        while (matcher.find()) {
            var close = matchingBrace(own, matcher.end() - 1, own.length());

            bodies.add(own.substring(matcher.end(), close));
        }

        return bodies;
    }

    private record Header(int bodyStart, List<String> supertypes, String components) {}

    private static Header parseHeader(String text, int from, int limit) {
        var index = skipGenerics(text, skipWhitespace(text, from));
        var components = "";

        index = skipWhitespace(text, index);

        if (index < limit && text.charAt(index) == '(') {
            var close = matchingParenthesis(text, index);

            components = text.substring(index + 1, close);
            index = close + 1;
        }

        var brace = bodyBrace(text, index, limit);

        if (brace < 0) {
            return null;
        }

        return new Header(brace, supertypes(text.substring(index, brace)), components);
    }

    private static int bodyBrace(String text, int from, int limit) {
        for (var i = from; i < limit; i++) {
            var c = text.charAt(i);

            if (c == '{') {
                return i;
            }

            if (c == ';' || c == '(' || c == ')' || c == '}' || c == '=') {
                return -1;
            }
        }

        return -1;
    }

    private static List<String> supertypes(String header) {
        var clause = PERMITS.matcher(header).replaceAll("")
                            .replaceAll("\\b(?:extends|implements)\\b", ",");
        var names = new ArrayList<String>();

        for (var piece : splitTopLevel(clause)) {
            var name = lastSegment(removeGenerics(piece).trim());

            if (!name.isEmpty()) {
                names.add(name);
            }
        }

        return names;
    }

    private static List<String> splitTopLevel(String text) {
        var pieces = new ArrayList<String>();
        var depth = 0;
        var start = 0;

        for (var i = 0; i < text.length(); i++) {
            var c = text.charAt(i);

            depth += c == '<' ? 1 : c == '>' ? -1 : 0;

            if (c == ',' && depth == 0) {
                pieces.add(text.substring(start, i));
                start = i + 1;
            }
        }

        pieces.add(text.substring(start));

        return pieces;
    }

    private static String removeGenerics(String text) {
        var result = new StringBuilder();
        var depth = 0;

        for (var i = 0; i < text.length(); i++) {
            var c = text.charAt(i);

            depth += c == '<' ? 1 : c == '>' ? -1 : 0;

            if (depth == 0 && c != '>') {
                result.append(c);
            }
        }

        return result.toString();
    }

    private static String lastSegment(String qualified) {
        return qualified.substring(qualified.lastIndexOf('.') + 1).trim();
    }

    // ---- lexical helpers

    private static int skipWhitespace(String text, int from) {
        var i = from;

        while (i < text.length() && Character.isWhitespace(text.charAt(i))) {
            i++;
        }

        return i;
    }

    private static int skipGenerics(String text, int from) {
        if (from >= text.length() || text.charAt(from) != '<') {
            return from;
        }

        var depth = 0;

        for (var i = from; i < text.length(); i++) {
            depth += text.charAt(i) == '<' ? 1 : text.charAt(i) == '>' ? -1 : 0;

            if (depth == 0) {
                return i + 1;
            }
        }

        return text.length();
    }

    private static int matchingBrace(String text, int open, int limit) {
        return matching(text, open, limit, '{', '}');
    }

    private static int matchingParenthesis(String text, int open) {
        return matching(text, open, text.length(), '(', ')');
    }

    private static int matching(String text, int open, int limit, char opener, char closer) {
        var depth = 0;

        for (var i = open; i < limit; i++) {
            var c = text.charAt(i);

            depth += c == opener ? 1 : c == closer ? -1 : 0;

            if (depth == 0) {
                return i;
            }
        }

        return limit - 1;
    }

    /// The text between the parenthesis at `open` and its match.
    private static String balancedParentheses(String text, int open) {
        return text.substring(open + 1, matchingParenthesis(text, open));
    }

    private static String lowerFirst(String name) {
        return Character.toLowerCase(name.charAt(0)) + name.substring(1);
    }

    private static String squeeze(String text) {
        return text.replaceAll("\\s+", " ").trim();
    }

    /// Replaces the content of comments, string literals, text blocks and character literals with spaces (newlines kept),
    /// so that braces and `.message()` inside them are invisible and every offset stays valid.
    static String strip(String source) {
        var out = source.toCharArray();
        var i = 0;

        while (i < out.length) {
            i = stripAt(source, out, i);
        }

        return new String(out);
    }

    private static int stripAt(String source, char[] out, int i) {
        if (source.startsWith("//", i)) {
            return blankTo(out, i, source.indexOf('\n', i) < 0 ? source.length() : source.indexOf('\n', i));
        }

        if (source.startsWith("/*", i)) {
            return blankTo(out, i, source.indexOf("*/", i + 2) < 0 ? source.length() : source.indexOf("*/", i + 2) + 2);
        }

        if (source.startsWith("\"\"\"", i)) {
            return blankTo(out, i, source.indexOf("\"\"\"", i + 3) < 0 ? source.length() : source.indexOf("\"\"\"", i + 3) + 3);
        }

        if (source.charAt(i) == '"' || source.charAt(i) == '\'') {
            return blankTo(out, i, literalEnd(source, i));
        }

        return i + 1;
    }

    private static int literalEnd(String source, int start) {
        var quote = source.charAt(start);
        var i = start + 1;

        while (i < source.length() && source.charAt(i) != quote && source.charAt(i) != '\n') {
            i += source.charAt(i) == '\\' ? 2 : 1;
        }

        return Math.min(i + 1, source.length());
    }

    private static int blankTo(char[] out, int from, int to) {
        for (var i = from; i < to; i++) {
            if (out[i] != '\n') {
                out[i] = ' ';
            }
        }

        return to;
    }
}
