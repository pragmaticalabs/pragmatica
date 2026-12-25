// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.lang;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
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
import java.util.regex.MatchResult;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.pragmatica.testlogging.ParallelScan;
import org.pragmatica.testlogging.SourceWalk;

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
///   A type whose one-argument constructor defaults its client text to that argument (`this(detail, detail)`) is judged on its
///   one-argument sites whatever client text it declares: the site hands the client the very text it passes.
///
/// A third check is on the type itself (#4081, H-form): a Cause type with a record component or field typed `Throwable`,
/// `Exception`, a `*Exception`, an `*Error` of `java.*`, or an `Option` of one of those, must implement `Cause.HoldsThrowable`
/// or declare a client text of its own, because the default `clientMessage()` is `message()` and a type that carries an
/// exception formats it there.
///
/// One hop is followed where the text is not passed to a Cause directly (#4081): to the `.apply(..)` of a field or local built
/// from `Causes.forXValues(template)`, to a call of a same-file method whose String parameter lands in a Cause's text, and, in
/// a `message()` body, to a same-file helper that formats Throwable text. A second hop is not followed.
///
/// The sink form (#4109): an operator warning's event is served by `GET /api/events`, so an argument of a sink call must not
/// read a failure's text (`message()`, `getMessage()`, a failure turned into a String); the sink takes the Cause or Throwable
/// itself and renders each side. A bare local is read through to its initializer, and a same-file method that forwards a
/// parameter into a sink call is judged at its callers, one hop.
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
    private static final Pattern STATIC_METHOD = Pattern.compile("\\bstatic\\s+[^;{=()]*?\\b\\w+\\s*\\(([^()]*)\\)\\s*\\{");
    private static final Pattern DUPLICATED_TAIL = Pattern.compile("\\b(\\w+)\\s*,\\s*\\1\\s*$");
    private static final Pattern DEFAULTING_CONSTRUCTOR = Pattern.compile("\\bthis\\s*\\(\\s*(\\w+)\\s*,\\s*\\1\\s*\\)");
    private static final Pattern STRING_COMPONENT = Pattern.compile("\\bString\\s+\\w+");
    private static final Pattern RECEIVER_MESSAGE = Pattern.compile("([\\w$]+)\\s*(\\(\\s*\\))?\\s*\\.\\s*message\\s*\\(\\s*\\)");
    private static final Pattern TYPE_REFERENCE_MESSAGE = Pattern.compile("((?:[A-Z][\\w$]*\\s*\\.\\s*)*[A-Z][\\w$]*)\\s*::\\s*message\\b");
    private static final Pattern EMBED_TEXT = Pattern.compile("\\.\\s*message\\s*\\(\\s*\\)|::\\s*message\\b");
    private static final Pattern THROWABLE_TEXT = Pattern.compile("\\.\\s*(?:getMessage|getLocalizedMessage)\\s*\\(\\s*\\)|::\\s*(?:getMessage|getLocalizedMessage)\\b");
    private static final Pattern CAUSE_CALL = Pattern.compile("(?<![\\w$.])(?:Causes\\s*\\.\\s*)?cause\\s*\\(");
    private static final Pattern LOG_CALL = Pattern.compile("\\b(?:log|LOG|logger|LOGGER|AuditLog)\\s*\\.\\s*\\w+\\s*\\(");
    private static final Pattern STATUS_VALUE = Pattern.compile("(?:\\bHttpStatus\\s*\\.\\s*[A-Z_0-9]+|\\bstatus\\s*(?:\\(\\s*\\))?)\\s*\\.\\s*message\\s*\\(\\s*\\)\\s*$");
    private static final Pattern WRITER_SCOPE = Pattern.compile("(?:^|/)(?:http|routes)/|/org/pragmatica/aether/api/");
    private static final Pattern EMBED = Pattern.compile("\\.\\s*message\\s*\\(\\s*\\)|::\\s*message\\b|\\bfromThrowable\\s*\\(");
    private static final Pattern NEW_SITE = Pattern.compile("\\bnew\\s+((?:[\\w$]+\\s*\\.\\s*)*[\\w$]+)\\s*(?:<[^>()]*>)?\\s*\\(");
    private static final Pattern FACTORY_SITE = Pattern.compile("\\b((?:[\\w$]+\\s*\\.\\s*)*[\\w$]+)\\s*\\.\\s*FACTORY\\s*\\.\\s*apply\\s*\\(");
    private static final Pattern STATIC_SITE = Pattern.compile("\\b((?:[A-Z][\\w$]*\\s*\\.\\s*)*[A-Z][\\w$]*)\\s*\\.\\s*([a-z][\\w$]*)\\s*\\(");
    private static final Pattern STATIC_ANY_SITE = Pattern.compile("\\b((?:[A-Z][\\w$]*\\s*\\.\\s*)*[A-Z][\\w$]*)\\s*\\.\\s*[a-z][\\w$]*\\s*\\(");
    private static final Pattern FN_FACTORY_FIELD = Pattern.compile("(?<![\\w$.])([\\w$]+)\\s*=\\s*Causes\\s*\\.\\s*for(?:OneValue|TwoValues|ThreeValues)\\s*\\(");
    private static final Pattern METHOD_DECLARATION = Pattern.compile("(?<![\\w$.])([A-Za-z_$][\\w$]*)\\s*\\(([^()]*)\\)\\s*(?:throws[^{;]*)?\\{");
    private static final Pattern STRING_PARAMETER = Pattern.compile("^(?:@[\\w$.]+\\s+)*(?:final\\s+)?String\\s+([\\w$]+)$");
    private static final Set<String> NOT_A_METHOD_HEAD = Set.of("if", "for", "while", "switch", "catch", "synchronized", "try", "do", "else", "return", "throw", "new", "case", "yield", "assert", "record", "class", "interface", "enum");
    private static final Pattern PACKAGE = Pattern.compile("\\bpackage\\s+([\\w.\\s]+?)\\s*;");
    private static final Pattern IMPORT = Pattern.compile("\\bimport\\s+(?:static\\s+)?([\\w.\\s*]+?)\\s*;");
    private static final Pattern PERMITS = Pattern.compile("\\bpermits\\b.*", Pattern.DOTALL);
    private static final Pattern THROWABLE_SHAPED = Pattern.compile("Throwable|Exception|Error|\\w+Exception");
    private static final Set<String> DATA_CONTAINERS = Set.of("Option", "Optional", "List", "Set", "Collection", "Map");
    private static final Pattern JAVA_PACKAGE = Pattern.compile("^(?:java|javax|jdk)\\.");
    private static final Pattern ANNOTATION = Pattern.compile("@[\\w.]+(?:\\([^)]*\\))?\\s*");
    private static final Pattern COMPONENT = Pattern.compile("^(?:final\\s+)?(.*\\S)\\s+(\\w+)$", Pattern.DOTALL);
    private static final Pattern FIELD_DECLARATION = Pattern.compile("(?:^|(?<=[;{}]))\\s*((?:(?:private|protected|public|static|final|volatile|transient)\\s+)*)([\\w.]+(?:\\s*<[^;=()]*>)?(?:\\s*\\[\\s*\\])*)\\s+(\\w+)\\s*(?:;|=)");
    /// The `java.lang`/`java.io` errors a component can be typed with without an import saying so.
    private static final Set<String> JAVA_ERRORS = Set.of("StackOverflowError", "OutOfMemoryError", "AssertionError", "LinkageError",
                                                          "VirtualMachineError", "NoClassDefFoundError", "ExceptionInInitializerError",
                                                          "UnsatisfiedLinkError", "IOError");
    private static final Pattern SINK_CALL = Pattern.compile("\\b(?:OperatorWarnings\\s*\\.\\s*raise|OperatorWarning\\s*\\.\\s*operatorWarning|BackupWarning\\s*\\.\\s*backupWarning|(?:ClusterEffect|NodeFsmEffect)\\s*\\.\\s*Warn(?:Resolved)?|\\bctx\\s*\\.\\s*warn)\\s*\\(|\\.\\s*emit\\s*\\((?=\\s*OperatorWarningCode\\b)|\\.\\s*(?:degraded|degradedFor|recovered|recoveredFor)\\s*\\(");
    private static final Pattern SPLIT_TEXT_CALL = Pattern.compile("\\bSplitText\\s*\\.\\s*splitText\\s*\\(");
    private static final String FAILURE_NAME = "(?:cause|failure|error|thrown|throwable|t|e|ex)";
    private static final Pattern FAILURE_AS_STRING = Pattern.compile("(?<![\\w$.])" + FAILURE_NAME + "\\s*\\.\\s*toString\\s*\\(|\\bString\\s*\\.\\s*valueOf\\s*\\(\\s*" + FAILURE_NAME + "\\s*\\)|\\+\\s*" + FAILURE_NAME + "\\b(?!\\s*[.(])|(?<![\\w$.])" + FAILURE_NAME + "\\s*\\+(?!\\+)");
    private static final Pattern BARE_NAME = Pattern.compile("[a-z][\\w$]*");
    private static final String CAUSE = "Cause";
    private static final String WRAPPED = "Wrapped";
    private static final String HOLDS_THROWABLE = "HoldsThrowable";

    private CauseClientTextScanner() {}

    /// A type found in a source file. `ownText` is its body without the bodies of nested types.
    record TypeDecl(String file,
                    String qualifiedName,
                    String simpleName,
                    List<String> supertypes,
                    boolean declaresClientMessage,
                    boolean storesMessage,
                    boolean defaultsClientText,
                    List<String> messageBodies,
                    String components,
                    String ownText) {}

    /// One violation: a Cause type that embeds another cause's text and has no client text of its own.
    record Hit(String qualifiedName, String file, String form, String evidence) {}

    /// The result of one scan: the violations and the numbers that show the scan reached something.
    record Result(List<Hit> hits, int typeCount, int causeTypeCount, int messageBodyCount, int constructionSiteCount, int causeCallCount, int writerFileCount, int oneHopSiteCount, int sinkCallCount) {}

    /// Every `.java` file under `root` that is main source (a `src/main/java` path), keyed by path relative to `root`.
    static Map<String, String> readMainSources(Path root) throws IOException {
        var sources = new TreeMap<String, String>();

        // #3703: the repository root spans modules, so the walk is SourceWalk's (it prunes target/ while a parallel build rewrites it).
        for (var file : SourceWalk.files(root)) {
            var relative = root.relativize(file).toString().replace('\\', '/');

            if (relative.endsWith(".java") && relative.contains("src/main/java/")) {
                sources.put(relative, Files.readString(file));
            }
        }

        return sources;
    }

    static Result scan(Map<String, String> sources) {
        var stripped = new LinkedHashMap<String, String>();
        var types = new ArrayList<TypeDecl>();

        // The per-file work runs on all threads (#4507); every list is concatenated in file order, so the findings are those of one thread.
        var files = List.copyOf(sources.entrySet());
        var texts = ParallelScan.map(files, entry -> strip(entry.getValue()));

        for (var i = 0; i < files.size(); i++) {
            stripped.put(files.get(i).getKey(), texts.get(i));
        }

        ParallelScan.map(List.copyOf(stripped.entrySet()), CauseClientTextScanner::typesOf).forEach(types::addAll);

        var index = new Index(stripped, types);
        // Index memoises with plain maps, so what the parallel steps below ask it must be answered here first: isCause for every
        // type (this filter), isCompliant and declaresClientText for every Cause type (the loop). Those steps only ask about Cause
        // types, so they only read.
        var causeTypes = types.stream().filter(index::isCause).toList();
        var hits = new ArrayList<Hit>();
        var messageBodies = 0;
        var throwableHelpers = new HashMap<String, Set<String>>();

        for (var type : causeTypes) {
            messageBodies += type.messageBodies().size();

            if (!index.isCompliant(type)) {
                hits.addAll(aForm(type, index));
            }

            if (!index.declaresClientText(type)) {
                hits.addAll(holdsThrowableForm(type, index));
                hits.addAll(throwableForm(type, throwableHelpers.computeIfAbsent(type.file(), file -> throwableHelpers(stripped.get(file)))));
            }
        }

        var sites = bForm(stripped, index, hits);
        var causeCalls = causeCallForm(stripped, hits);
        var writerFiles = writerForm(stripped, index, hits);
        var oneHopSites = oneHopForm(stripped, index, hits);
        var sinkCalls = sinkForm(stripped, index, hits);

        return new Result(deduplicate(hits), types.size(), causeTypes.size(), messageBodies, sites, causeCalls, writerFiles, oneHopSites, sinkCalls);
    }

    /// One form's step over one file: it adds its hits to `found` and returns how many sites it judged.
    private interface FileForm {
        int judge(String file, String text, List<Hit> found);
    }

    private record Judged(int sites, List<Hit> found) {}

    /// Runs `form` over every file on all threads, then appends the hits in file order and sums the counts.
    private static int perFile(Map<String, String> stripped, List<Hit> hits, FileForm form) {
        var judged = ParallelScan.map(List.copyOf(stripped.entrySet()), entry -> {
            var found = new ArrayList<Hit>();
            var sites = form.judge(entry.getKey(), entry.getValue(), found);

            return new Judged(sites, found);
        });

        judged.forEach(file -> hits.addAll(file.found()));

        return judged.stream().mapToInt(Judged::sites).sum();
    }

    private static List<TypeDecl> typesOf(Map.Entry<String, String> file) {
        var types = new ArrayList<TypeDecl>();

        parseRegion(file.getKey(), file.getValue(), 0, file.getValue().length(), "", types);

        return types;
    }

    private static List<Hit> deduplicate(List<Hit> hits) {
        var unique = new LinkedHashMap<String, Hit>();

        hits.forEach(hit -> unique.putIfAbsent(hit.qualifiedName() + "|" + hit.file() + "|" + hit.form() + "|" + (Set.of("W", "S", "E").contains(hit.form()) ? hit.evidence() : ""), hit));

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

    // ---- H-form (#4081): a Cause type that carries a Throwable and neither implements HoldsThrowable nor declares a client text

    private static List<Hit> holdsThrowableForm(TypeDecl type, Index index) {
        var hits = new ArrayList<Hit>();

        for (var piece : splitTopLevel(ANNOTATION.matcher(type.components()).replaceAll(""))) {
            var component = COMPONENT.matcher(piece.trim());

            if (component.matches() && index.isThrowableType(component.group(1), type.file())) {
                hits.add(new Hit(type.qualifiedName(), type.file(), "H", "component " + component.group(2) + ": " + component.group(1).replaceAll("\\s+", "")));
            }
        }

        var fields = FIELD_DECLARATION.matcher(ANNOTATION.matcher(memberLevel(type.ownText())).replaceAll(""));

        while (fields.find()) {
            if (!fields.group(1).contains("static") && index.isThrowableType(fields.group(2), type.file())) {
                hits.add(new Hit(type.qualifiedName(), type.file(), "H", "field " + fields.group(3) + ": " + fields.group(2).replaceAll("\\s+", "")));
            }
        }

        return hits;
    }

    /// The own text of a type with the content of every brace pair blanked: what is left declares members, and holds no statement.
    private static String memberLevel(String own) {
        var out = new StringBuilder(own.length());
        var depth = 0;

        for (var i = 0; i < own.length(); i++) {
            var c = own.charAt(i);

            if (c == '}') {
                depth--;
            }

            out.append(depth > 0 ? ' ' : c);

            if (c == '{') {
                depth++;
            }
        }

        return out.toString();
    }

    // ---- throwable form (throwable text): a Cause type whose message() formats Throwable text and declares no client text

    // One hop (#4081): a call to, or a reference of, a same-file helper whose body formats Throwable text counts as throwable text.

    private static List<Hit> throwableForm(TypeDecl type, Set<String> helpers) {
        var helperUse = helperUse(helpers);

        return type.messageBodies()
                   .stream()
                   .filter(body -> THROWABLE_TEXT.matcher(body).find() || helperUse.matcher(body).find())
                   .map(body -> new Hit(type.qualifiedName(), type.file(), "T", squeeze(body)))
                   .toList();
    }

    // ---- cause-call form (throwable text): Causes.cause(..) built from Throwable text. The cause is the base Cause, so its client
    // text IS the throwable text; the fix is a fixed text, or fromThrowable (hidden client text), at the construction site.

    private static int causeCallForm(Map<String, String> stripped, List<Hit> hits) {
        return perFile(stripped, hits, (file, text, found) -> {
            var matcher = CAUSE_CALL.matcher(text);
            var calls = 0;

            while (matcher.find()) {
                calls++;

                var arguments = balancedParentheses(text, matcher.end() - 1);

                if (THROWABLE_TEXT.matcher(arguments).find()) {
                    found.add(new Hit(file, file, "S", lineOf(text, matcher.start()) + ": " + squeeze(arguments)));
                }
            }

            return calls;
        });
    }

    // ---- one-hop form (#4081): text that reaches a Cause's client text through a Fn field or a helper parameter. The blind spot of
    // the cause-call form is a call that is not itself a Cause construction but is one hop from it; three were seen (a
    // `Causes.forTwoValues` field applied to a held cause's message(), the same with a field applied to Throwable text, and a
    // helper whose String parameter becomes a Cause's text). The chain is followed ONE hop only: a parameter forwarded to a second
    // helper, a Fn field declared in another file, or a helper reached through an interface is out of reach, by design.

    /// A String parameter of a method in `file` that lands in the text slot of a Cause built in the method's body.
    private record Intake(String method, int arity, int position) {}

    private record MethodDecl(String name, int start, List<String> parameters, String body) {}

    private static int oneHopForm(Map<String, String> stripped, Index index, List<Hit> hits) {
        return perFile(stripped, hits, (file, text, found) -> {
            var methods = methodDeclarations(text);
            var fields = fnFactoryFields(text);

            return fnApplySites(file, text, fields, index, found) + helperSites(file, text, methods, fields, index, found);
        });
    }

    /// The names of the fields and locals initialised from a `Causes.forXValues(template)` factory (the template only: that factory's
    /// client text IS its formatted text). The typed factories (a cause factory as second argument) are left to their cause type.
    private static Set<String> fnFactoryFields(String text) {
        var names = new TreeSet<String>();
        var matcher = FN_FACTORY_FIELD.matcher(text);

        while (matcher.find()) {
            if (isSingleArgument(balancedParentheses(text, matcher.end() - 1))) {
                names.add(matcher.group(1));
            }
        }

        return names;
    }

    private static Pattern fnApplyPattern(Set<String> names) {
        return Pattern.compile("(?<![\\w$])(?:" + String.join("|", names.stream().map(Pattern::quote).toList()) + ")\\s*\\.\\s*apply\\s*\\(");
    }

    private static int fnApplySites(String file, String text, Set<String> fields, Index index, List<Hit> hits) {
        if (fields.isEmpty()) {
            return 0;
        }

        var matcher = fnApplyPattern(fields).matcher(text);
        var sites = 0;

        while (matcher.find()) {
            sites++;
            addOneHopHit(file, text, lineOf(text, matcher.start()) + ": " + squeeze(matcher.group().replaceAll("\\s*\\(\\s*$", "")), balancedParentheses(text, matcher.end() - 1), index, hits);
        }

        return sites;
    }

    private static int helperSites(String file, String text, List<MethodDecl> methods, Set<String> fields, Index index, List<Hit> hits) {
        var declarations = new TreeSet<Integer>();
        var sites = 0;

        methods.forEach(method -> declarations.add(method.start()));

        for (var intake : intakes(file, methods, fields, index)) {
            var matcher = Pattern.compile("(?<![\\w$])" + Pattern.quote(intake.method()) + "\\s*\\(").matcher(text);

            while (matcher.find()) {
                var arguments = splitArguments(balancedParentheses(text, matcher.end() - 1));

                if (!declarations.contains(matcher.start()) && arguments.size() == intake.arity()) {
                    sites++;
                    addOneHopHit(file, text, lineOf(text, matcher.start()) + ": " + intake.method(), arguments.get(intake.position()), index, hits);
                }
            }
        }

        return sites;
    }

    private static List<Intake> intakes(String file, List<MethodDecl> methods, Set<String> fields, Index index) {
        var intakes = new ArrayList<Intake>();

        for (var method : methods) {
            for (var position = 0; position < method.parameters().size(); position++) {
                var parameter = STRING_PARAMETER.matcher(method.parameters().get(position).trim());

                if (parameter.matches() && reachesClientText(file, method, parameter.group(1), fields, index)) {
                    intakes.add(new Intake(method.name(), method.parameters().size(), position));
                }
            }
        }

        return intakes;
    }

    /// True when `parameter` appears in the arguments of a Cause construction in `body`: `Causes.cause(..)`, a `forXValues` field's
    /// `apply(..)`, or a construction site of a Cause type that does not decide its own client text for that site.
    private static boolean reachesClientText(String file, MethodDecl method, String parameter, Set<String> fields, Index index) {
        var use = Pattern.compile("(?<![\\w$.])" + Pattern.quote(parameter) + "(?![\\w$])");
        var body = method.body();

        return takes(CAUSE_CALL, body, use)
               || !fields.isEmpty() && takes(fnApplyPattern(fields), body, use)
               || takesAtSite(file, method, use, NEW_SITE, 1, -1, index)
               || takesAtSite(file, method, use, FACTORY_SITE, 1, -1, index)
               || takesAtSite(file, method, use, STATIC_SITE, 1, 2, index);
    }

    private static boolean takes(Pattern call, String body, Pattern use) {
        var matcher = call.matcher(body);

        while (matcher.find()) {
            if (use.matcher(balancedParentheses(body, matcher.end() - 1)).find()) {
                return true;
            }
        }

        return false;
    }

    /// A type's own type-named factory (`viaNamed` declared inside `ViaNamed`) is not an intake: its callers are the construction sites
    /// the B-form and the C-form already judge, so a hit there would only repeat theirs. A factory on another type that delegates to it
    /// (`ConfigError.invalidConfig` over `InvalidConfig.invalidConfig`) is an intake.
    private static boolean takesAtSite(String file, MethodDecl method, Pattern use, Pattern pattern, int typeGroup, int factoryGroup, Index index) {
        var body = method.body();
        var matcher = pattern.matcher(body);

        while (matcher.find()) {
            var path = typePath(matcher.group(typeGroup));
            var simple = path.substring(path.lastIndexOf('.') + 1);

            if (isTypeNamedFactory(matcher, simple, factoryGroup)) {
                var resolved = index.resolveSite(path, file);
                var arguments = balancedParentheses(body, matcher.end() - 1);
                var ownFactory = lowerFirst(simple).equals(method.name()) && resolved.stream().allMatch(type -> type.ownText().contains(body));

                if (!ownFactory && !resolved.isEmpty() && use.matcher(arguments).find() && !resolved.stream().allMatch(type -> coversSite(type, arguments, index))) {
                    return true;
                }
            }
        }

        return false;
    }

    private static void addOneHopHit(String file, String text, String evidence, String argument, Index index, List<Hit> hits) {
        if (THROWABLE_TEXT.matcher(argument).find() || EMBED_TEXT.matcher(withoutValueEmbeds(argument, text, file, index)).find()) {
            hits.add(new Hit(file, file, "S", evidence + ": " + squeeze(argument)));
        }
    }

    /// The names of the methods in `text` whose body formats Throwable text; `message` itself is the Cause's own, not a helper.
    private static Set<String> throwableHelpers(String text) {
        var names = new TreeSet<String>();

        methodDeclarations(text).stream()
                                .filter(method -> THROWABLE_TEXT.matcher(method.body()).find())
                                .forEach(method -> names.add(method.name()));
        names.remove("message");
        names.remove("clientMessage");
        return names;
    }

    private static Pattern helperUse(Set<String> helpers) {
        var names = String.join("|", helpers.stream().map(Pattern::quote).toList());

        return helpers.isEmpty()
               ? Pattern.compile("(?!)")
               : Pattern.compile("(?<![\\w$.])(?:" + names + ")\\s*\\(|::\\s*(?:" + names + ")\\b");
    }

    /// Every method or constructor declaration in `text` with its parameters and body. A declaration is a name and a parameter list
    /// followed by a body, whose preceding token is a type (so `if (..) {`, `new T(..) {` and `record R(..) {` are not).
    private static List<MethodDecl> methodDeclarations(String text) {
        var found = new ArrayList<MethodDecl>();
        var matcher = METHOD_DECLARATION.matcher(text);

        while (matcher.find()) {
            if (!NOT_A_METHOD_HEAD.contains(matcher.group(1)) && followsAType(text, matcher.start(1))) {
                var open = matcher.end() - 1;
                var body = text.substring(open + 1, matchingBrace(text, open, text.length()));

                found.add(new MethodDecl(matcher.group(1), matcher.start(1), matcher.group(2).isBlank() ? List.of() : splitTopLevel(matcher.group(2)), body));
            }
        }

        return found;
    }

    /// True when the token before `at` is a return type or a modifier: an identifier, a generic close or an array close, and not a keyword.
    private static boolean followsAType(String text, int at) {
        var end = at;

        while (end > 0 && Character.isWhitespace(text.charAt(end - 1))) {
            end--;
        }

        if (end == 0 || !(Character.isJavaIdentifierPart(text.charAt(end - 1)) || text.charAt(end - 1) == '>' || text.charAt(end - 1) == ']')) {
            return false;
        }

        var start = end;

        while (start > 0 && Character.isJavaIdentifierPart(text.charAt(start - 1))) {
            start--;
        }

        return !NOT_A_METHOD_HEAD.contains(text.substring(start, end));
    }

    /// The arguments of a call, split at commas outside any bracket (a lambda's `->` and a nested call's commas do not split).
    private static List<String> splitArguments(String arguments) {
        var pieces = new ArrayList<String>();
        var depth = 0;
        var start = 0;

        for (var i = 0; i < arguments.length(); i++) {
            var c = arguments.charAt(i);

            depth += "([{".indexOf(c) >= 0 ? 1 : ")]}".indexOf(c) >= 0 ? -1 : 0;

            if (c == ',' && depth == 0) {
                pieces.add(arguments.substring(start, i));
                start = i + 1;
            }
        }

        pieces.add(arguments.substring(start));

        return pieces;
    }

    // ---- writer form (throwable text): a class in a client-response package reads a Cause's message(), or Throwable text, outside a log call

    private static int writerForm(Map<String, String> stripped, Index index, List<Hit> hits) {
        return perFile(stripped, hits, (file, text, found) -> {
            if (!WRITER_SCOPE.matcher(file).find()) {
                return 0;
            }

            if (!index.fileDecidesClientText(file)) {
                writerHits(file, text, causeBodiesBlanked(file, text, index), index, found);
            }

            return 1;
        });
    }

    /// A Cause type's own `message()` body is the A-form's business (and a type with a client text may format its own message()),
    /// so the writer form looks at everything else in the file.
    private static String causeBodiesBlanked(String file, String text, Index index) {
        var out = text.toCharArray();

        index.causeTypesOf(file)
             .forEach(type -> type.messageBodies().forEach(body -> blankBody(out, text, body)));

        return new String(out);
    }

    private static void blankBody(char[] out, String text, String body) {
        var at = text.indexOf(body);

        if (at >= 0) {
            blankTo(out, at, at + body.length());
        }
    }

    private static void writerHits(String file, String text, String blanked, Index index, List<Hit> hits) {
        var visible = blankClientTextedSites(blankLogCalls(blanked), file, index);
        var embed = EMBED_TEXT.matcher(visible);

        while (embed.find()) {
            if (!isSelfOrValue(visible, embed.start(), embed.end(), text, file, index)) {
                hits.add(new Hit(file, file, "W", lineOf(text, embed.start()) + ": " + squeeze(excerpt(visible, embed.start()))));
            }
        }

        var throwable = THROWABLE_TEXT.matcher(visible);

        while (throwable.find()) {
            hits.add(new Hit(file, file, "W", lineOf(text, throwable.start()) + ": " + squeeze(excerpt(visible, throwable.start()))));
        }
    }

    /// The call is on `this`/`super`, or its receiver is declared as a value type (a status, a response record).
    private static boolean isSelfOrValue(String visible, int start, int end, String scope, String file, Index index) {
        var window = visible.substring(Math.max(0, start - 120), end);
        var receiver = lastMatch(RECEIVER_MESSAGE, window);

        if (visible.startsWith("::", start)) {
            var reference = lastMatch(TYPE_REFERENCE_MESSAGE, window);

            return reference != null && index.isValueType(lastSegment(typePath(reference.group(1))), file);
        }

        return STATUS_VALUE.matcher(window).find()
               || receiver != null
               && (SELF_MESSAGE.matcher(receiver.group()).matches()
                   || isValueReceiver(receiver.group(1), receiver.group(2) != null, scope, file, index));
    }

    private static MatchResult lastMatch(Pattern pattern, String window) {
        var matcher = pattern.matcher(window);
        MatchResult last = null;

        while (matcher.find()) {
            if (matcher.end() == window.length()) {
                last = matcher.toMatchResult();
            }
        }

        return last;
    }

    /// The text with the arguments blanked of every call that builds a Cause type declaring a client text of its own (a
    /// constructor, or a static method of the type): such a type decides what the client reads, whatever it is handed.
    private static String blankClientTextedSites(String text, String file, Index index) {
        var out = text.toCharArray();

        for (var pattern : List.of(NEW_SITE, STATIC_ANY_SITE)) {
            var matcher = pattern.matcher(text);

            while (matcher.find()) {
                var resolved = index.resolveSite(typePath(matcher.group(1)), file);

                if (!resolved.isEmpty() && resolved.stream().allMatch(type -> coversSite(type, balancedParentheses(text, matcher.end() - 1), index))) {
                    blankTo(out, matcher.end() - 1, matching(text, matcher.end() - 1, text.length(), '(', ')'));
                }
            }
        }

        return new String(out);
    }

    /// The text with the arguments of every logging call blanked: log text is for the operator, `message()` is its right text.
    private static String blankLogCalls(String text) {
        var out = text.toCharArray();
        var matcher = LOG_CALL.matcher(text);

        while (matcher.find()) {
            var open = matcher.end() - 1;
            var close = matching(text, open, text.length(), '(', ')');

            blankTo(out, open, close);
        }

        return new String(out);
    }

    private static String excerpt(String text, int at) {
        return text.substring(Math.max(0, at - 60), Math.min(text.length(), at + 40));
    }

    private static int lineOf(String text, int offset) {
        var line = 1;

        for (var i = 0; i < offset && i < text.length(); i++) {
            line += text.charAt(i) == '\n' ? 1 : 0;
        }

        return line;
    }

    // ---- sink form (#4109): a failure enters the operator-warning sink as itself, never as its text

    private static int sinkForm(Map<String, String> stripped, Index index, List<Hit> hits) {
        var calls = 0;

        for (var entry : stripped.entrySet()) {
            var file = entry.getKey();
            var text = entry.getValue();
            var sink = SINK_CALL.matcher(text);

            while (sink.find()) {
                calls++;
                var open = sink.end() - 1;

                splitArguments(balancedParentheses(text, open)).forEach(argument -> addSinkHit(file, text, open, argument, index, hits));
            }

            var split = SPLIT_TEXT_CALL.matcher(text);

            while (split.find()) {
                var open = split.end() - 1;
                var arguments = splitArguments(balancedParentheses(text, open));

                // Of the two-text form only the second reaches the event; the first is the log's.
                arguments.subList(arguments.size() == 2 ? 1 : 0, arguments.size())
                         .forEach(argument -> addSinkHit(file, text, open, argument, index, hits));
            }

            sinkHelperSites(file, text, index, hits);
        }

        return calls;
    }

    private static void sinkHelperSites(String file, String text, Index index, List<Hit> hits) {
        for (var method : methodDeclarations(text)) {
            for (var position = 0; position < method.parameters().size(); position++) {
                if (!reachesSink(method, parameterName(method.parameters().get(position)))) {
                    continue;
                }

                var call = Pattern.compile("(?<![\\w$.])" + Pattern.quote(method.name()) + "\\s*\\(").matcher(text);

                while (call.find()) {
                    var open = call.end() - 1;
                    var arguments = splitArguments(balancedParentheses(text, open));

                    if (arguments.size() == method.parameters().size()) {
                        addSinkHit(file, text, open, arguments.get(position), index, hits);
                    }
                }
            }
        }
    }

    /// The parameter is used as itself (not as a receiver) in the arguments of a sink call inside the method.
    private static boolean reachesSink(MethodDecl method, String parameter) {
        if (parameter.isEmpty()) {
            return false;
        }

        var use = Pattern.compile("(?<![\\w$.])" + Pattern.quote(parameter) + "(?![\\w$])(?!\\s*[.(])");
        var sink = SINK_CALL.matcher(method.body());

        while (sink.find()) {
            if (use.matcher(balancedParentheses(method.body(), sink.end() - 1)).find()) {
                return true;
            }
        }

        return false;
    }

    private static void addSinkHit(String file, String text, int callStart, String argument, Index index, List<Hit> hits) {
        var read = BARE_NAME.matcher(argument.trim()).matches() ? initializer(text, argument.trim(), callStart) : argument;
        var visible = blankSplitTexts(read);

        if (readsFailureText(visible, text, file, index)) {
            hits.add(new Hit(file, file, "E", lineOf(text, callStart) + ": " + squeeze(read)));
        }
    }

    /// The nearest `var name = ..;` or `String name = ..;` before the call; the name itself when there is none.
    private static String initializer(String text, String name, int before) {
        var declaration = Pattern.compile("\\b(?:var|String)\\s+" + Pattern.quote(name) + "\\s*=\\s*([^;]*);").matcher(text.substring(0, before));
        var found = name;

        while (declaration.find()) {
            found = declaration.group(1);
        }

        return found;
    }

    /// A nested two-text argument is judged by its own call: its first text is the log's.
    private static String blankSplitTexts(String argument) {
        var out = argument.toCharArray();
        var matcher = SPLIT_TEXT_CALL.matcher(argument);

        while (matcher.find()) {
            var open = matcher.end() - 1;

            blankTo(out, open, matching(argument, open, argument.length(), '(', ')'));
        }

        return new String(out);
    }

    private static boolean readsFailureText(String argument, String scope, String file, Index index) {
        var embed = EMBED_TEXT.matcher(argument);

        while (embed.find()) {
            if (!isSelfOrValue(argument, embed.start(), embed.end(), scope, file, index)) {
                return true;
            }
        }

        return THROWABLE_TEXT.matcher(argument).find() || FAILURE_AS_STRING.matcher(argument).find();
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
        return perFile(stripped, hits, (file, text, found) -> siteHits(file, text, NEW_SITE, 1, -1, index, found)
                                                              + siteHits(file, text, FACTORY_SITE, 1, -1, index, found)
                                                              + siteHits(file, text, STATIC_SITE, 1, 2, index, found));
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
        if (resolved.isEmpty()) {
            return;
        }

        var arguments = balancedParentheses(text, argsStart - 1);

        addStoredMessageHit(file, text, arguments, resolved, index, hits);
        addThrowableHit(file, arguments, resolved, index, hits);
    }

    private static void addStoredMessageHit(String file, String text, String arguments, List<TypeDecl> resolved, Index index, List<Hit> hits) {
        var violating = resolved.stream().filter(TypeDecl::storesMessage).toList();

        if (violating.isEmpty() || violating.stream().anyMatch(type -> index.isCompliant(type) && !defaultsClientTextAt(type, arguments))) {
            return;
        }

        if (EMBED_TEXT.matcher(withoutValueEmbeds(arguments, text, file, index)).find()) {
            violating.forEach(type -> hits.add(new Hit(type.qualifiedName(), file, "B", squeeze(arguments))));
        }
    }

    /// C-form: Throwable text handed to a Cause constructor or factory; only a declared client text keeps it from the client.
    private static void addThrowableHit(String file, String arguments, List<TypeDecl> resolved, Index index, List<Hit> hits) {
        if (THROWABLE_TEXT.matcher(arguments).find() && !resolved.stream().allMatch(type -> coversSite(type, arguments, index))) {
            resolved.forEach(type -> hits.add(new Hit(type.qualifiedName(), file, "C", squeeze(arguments))));
        }
    }

    /// The type decides the client text of what this site builds. A type that has its client text only as a record component
    /// does not decide it when the site omits that component: a secondary constructor then fills it from the message.
    private static boolean coversSite(TypeDecl type, String arguments, Index index) {
        var componentOnly = CLIENT_MESSAGE_COMPONENT.matcher(type.components()).find() && !CLIENT_MESSAGE_METHOD.matcher(type.ownText()).find();
        var omitted = componentOnly && splitTopLevel(arguments).size() < splitTopLevel(type.components()).size();

        return index.declaresClientText(type) && !omitted && !defaultsClientTextAt(type, arguments);
    }

    /// True when a site with these `arguments` hands the type its client text by default: the one-argument form of a constructor
    /// that defaults it (`this(detail, detail)`), or a call with as many arguments as a static factory of the type that passes one
    /// of its parameters into both the message and the client-text slot (`new T(field, message, message)`). Either way the site
    /// hands the client the very text it passes, whatever client text the type declares for the other forms.
    private static boolean defaultsClientTextAt(TypeDecl type, String arguments) {
        return type.defaultsClientText() && isSingleArgument(arguments)
               || defaultingFactoryArities(type).contains(splitTopLevel(arguments).size());
    }

    /// The parameter counts of the static factories of `type` whose body builds the type with one of its own parameters twice in
    /// a row at the end of the argument list: that parameter lands in the message slot and the client-text slot alike. Judged from
    /// the type's own text, so a factory in another type is not seen; text passed through a private helper's parameter is not
    /// followed (that needs data flow, and is the opt-in client text of #4081).
    private static Set<Integer> defaultingFactoryArities(TypeDecl type) {
        var arities = new TreeSet<Integer>();
        var methods = STATIC_METHOD.matcher(type.ownText());

        while (methods.find()) {
            var parameters = splitTopLevel(methods.group(1)).stream().map(CauseClientTextScanner::parameterName).toList();
            var open = methods.end() - 1;
            var body = type.ownText().substring(open, matchingBrace(type.ownText(), open, type.ownText().length()) + 1);

            if (!parameters.isEmpty() && buildsWithOneParameterTwice(body, type.simpleName(), parameters)) {
                arities.add(parameters.size());
            }
        }

        return arities;
    }

    private static boolean buildsWithOneParameterTwice(String body, String typeName, List<String> parameters) {
        var construction = Pattern.compile("\\bnew\\s+" + Pattern.quote(typeName) + "\\s*\\(").matcher(body);

        while (construction.find()) {
            var tail = DUPLICATED_TAIL.matcher(balancedParentheses(body, construction.end() - 1));

            if (tail.find() && parameters.contains(tail.group(1))) {
                return true;
            }
        }

        return false;
    }

    private static String parameterName(String parameter) {
        var words = parameter.trim().split("\\s+");

        return words[words.length - 1];
    }

    /// True when `arguments` (the text between a call's parentheses) has no comma outside nested brackets: a one-argument call.
    /// A type whose one-argument constructor defaults its client text to that argument (`this(detail, detail)`) hands the
    /// client whatever such a site passes, whatever client text the type declares for the other forms.
    private static boolean isSingleArgument(String arguments) {
        var depth = 0;

        for (var i = 0; i < arguments.length(); i++) {
            var c = arguments.charAt(i);

            depth += "([{".indexOf(c) >= 0 ? 1 : ")]}".indexOf(c) >= 0 ? -1 : 0;

            if (c == ',' && depth == 0) {
                return false;
            }
        }

        return true;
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
        private final Map<TypeDecl, Boolean> clientTextMemo = new IdentityHashMap<>();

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
                         || type.supertypes().contains(WRAPPED)
                         || type.supertypes()
                                .stream()
                                .anyMatch(name -> resolveSupertype(name, type.file()).stream().anyMatch(this::isCause));

            causeMemo.put(type, result);

            return result;
        }

        /// A sealed family named by its parent (`CodecError.codecFailure(..)`) has a client text when every member declares one.
        private boolean everyMemberDeclaresClientText(TypeDecl type) {
            var members = byName.values()
                                .stream()
                                .flatMap(List::stream)
                                .filter(candidate -> candidate.file().equals(type.file())
                                                     && candidate.qualifiedName().startsWith(type.qualifiedName() + ".")
                                                     && isCause(candidate))
                                .toList();

            return !members.isEmpty() && members.stream().allMatch(this::declaresClientText);
        }

        /// A file whose top-level types are Cause families that all declare a client text: they decide what the client
        /// reads, so the text they format for message() (and for the log) is not what reaches it.
        boolean fileDecidesClientText(String file) {
            var tops = causeTypesOf(file).stream().filter(type -> !type.qualifiedName().contains(".")).toList();

            return !tops.isEmpty() && tops.stream().allMatch(this::declaresClientText);
        }

        List<TypeDecl> causeTypesOf(String file) {
            return byName.values()
                         .stream()
                         .flatMap(List::stream)
                         .filter(type -> type.file().equals(file) && isCause(type))
                         .toList();
        }

        /// True when `type` (as written in a component or field of `file`) is a Throwable, an array of one, or a data container
        /// (`Option`, `Optional`, `List`, `Set`, `Collection`, `Map` values) of one; function types such as `Fn1` or `Supplier` are not. A name qualified outside `java.*` is a repository type only when the
        /// repository declares its simple name, else it is judged by shape (a library exception). A type variable bounded by a
        /// throwable is not seen: the scanner does not capture type parameters (#4081 NIT-1); a simple name that a Cause type of the repository declares in the same file, or that
        /// the file imports, is that Cause (`CoreError.Exception` is a Cause, not a throwable).
        boolean isThrowableType(String written, String file) {
            var name = written.replaceAll("\\s+", "").replaceAll("(?:\\[\\]|\\.\\.\\.)+$", "").replaceFirst("^\\?(?:extends|super)?", "");
            var open = name.indexOf('<');

            if (open >= 0 && name.endsWith(">")) {
                var container = lastSegment(name.substring(0, open));
                var arguments = splitTopLevel(name.substring(open + 1, name.length() - 1));

                // Only data containers hold a value; a function type (Fn1, Supplier...) holds behaviour, not a throwable.
                return DATA_CONTAINERS.contains(container)
                       && (container.equals("Map") ? isThrowableType(arguments.getLast(), file) : arguments.stream().anyMatch(argument -> isThrowableType(argument, file)));
            }

            var simple = lastSegment(name);

            if (name.contains(".") && !JAVA_PACKAGE.matcher(name).find() && byName.containsKey(simple)) {
                return false;
            }

            var shaped = THROWABLE_SHAPED.matcher(simple).matches()
                         || simple.endsWith("Error") && (JAVA_ERRORS.contains(simple) || importedFromJava(simple, file));

            return shaped && !isCauseNamedHere(simple, file);
        }

        private boolean importedFromJava(String simple, String file) {
            return imports.getOrDefault(file, List.of()).stream().anyMatch(imported -> imported.endsWith("." + simple) && JAVA_PACKAGE.matcher(imported).find());
        }

        private boolean isCauseNamedHere(String simple, String file) {
            return byName.getOrDefault(simple, List.of())
                         .stream()
                         .anyMatch(type -> isCause(type)
                                           && (type.file().equals(file)
                                               || imports.getOrDefault(file, List.of()).stream().anyMatch(imported -> imported.endsWith("." + simple))));
        }

        /// A type has a client text of its own when it, or a supertype (never `Cause`), declares `clientMessage()`, or when it
        /// implements `HoldsThrowable` (#4081), whose default is the fixed class text.
        /// `Wrapped` does not count (its default derives from the held cause, which says nothing about text a constructor was
        /// handed), and it is a Cause whether or not the scanned sources declare it.
        boolean declaresClientText(TypeDecl type) {
            var known = clientTextMemo.get(type);

            if (known != null) {
                return known;
            }

            clientTextMemo.put(type, false);

            var result = type.declaresClientMessage()
                         || type.supertypes().contains(HOLDS_THROWABLE)
                         || type.supertypes()
                                .stream()
                                .filter(name -> !name.equals(CAUSE) && !name.equals(WRAPPED))
                                .anyMatch(name -> resolveSupertype(name, type.file()).stream().anyMatch(this::declaresClientText))
                         || everyMemberDeclaresClientText(type);

            clientTextMemo.put(type, result);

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
                         || type.supertypes().contains(HOLDS_THROWABLE)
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
        var defaultsClientText = DEFAULTING_CONSTRUCTOR.matcher(own).find();

        return new TypeDecl(file,
                            qualified,
                            name,
                            header.supertypes(),
                            declaresClientMessage,
                            storesMessage,
                            defaultsClientText,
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
