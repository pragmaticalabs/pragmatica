package org.pragmatica.jbct.lint.cst.rules;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.MatchResult;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import org.pragmatica.jbct.lint.cst.filetype.FileTypeClassifier;
import org.pragmatica.jbct.lint.cst.shape.MethodShapeClassifier;
import org.pragmatica.jbct.lint.cst.shape.MethodShapeClassifier.ReturnedChain;
import org.pragmatica.jbct.parser.CstNodes;
import org.pragmatica.jbct.parser.Cursor;
import org.pragmatica.jbct.parser.RuleKind;

import static org.pragmatica.jbct.parser.CstNodes.*;


/// Whether the returned chain of a method composes two I/O steps, read from syntax alone (#2527). A step is a `lift`
/// or a call on an injected dependency; see [CstIoCompositionRule] for what counts and what cannot be told.
final class StepComposition {
    private static final Set<String> DEPENDENT_LINKS = Set.of("flatMap", "andThen", "flatMapWith");

    private static final Set<String> TRANSFORM_LINKS = Set.of("map",
                                                              "mapError",
                                                              "filter",
                                                              "recover",
                                                              "onSuccess",
                                                              "onFailure",
                                                              "onResult",
                                                              "withResult",
                                                              "timeout",
                                                              "async",
                                                              "or",
                                                              "orElse",
                                                              "fold",
                                                              "mapToUnit");

    private static final Pattern LINK_NAME = Pattern.compile("^\\.\\s*(?:<[^>]*>\\s*)?([A-Za-z_$][\\w$]*)\\s*\\(");
    private static final Pattern LIFT_CALL = Pattern.compile("\\blift\\d*\\s*\\(");

    private static final Pattern PROMISE_JOIN = Pattern.compile("(?<![\\w$.])Promise\\s*\\.\\s*(?:<[^>]*>\\s*)?(?:all|allOrCancel|any)\\b");

    private static final Pattern VALUE_JOIN = Pattern.compile("^(?:Result|Option)\\s*\\.\\s*(?:<[^>]*>\\s*)?(?:all|any)\\b");

    private static final Pattern DECLARED_NAME = Pattern.compile("^\\s*([A-Za-z_$][\\w$]*)");

    private StepComposition() {}

    static boolean composesSteps(Cursor root, Cursor method) {
        return MethodShapeClassifier.returnedChain(method)
                                    .map(chain -> composes(chain,
                                                           Dependencies.dependencies(injected(root, method, chain))))
                                    .or(false);
    }

    private static boolean composes(ReturnedChain chain, Dependencies dependencies) {
        var segments = Segments.segments(chain);
        var later = segments.dependent();

        if (PROMISE_JOIN.matcher(segments.first()).find() || later.stream()
                                                                  .anyMatch(args -> PROMISE_JOIN.matcher(args).find())) {
            return true;
        }

        var laterSteps = later.stream().filter(dependencies::isLaterStep).count();

        return firstSteps(segments.first(), dependencies) + laterSteps >= 2;
    }

    /// The steps of the first operation: one, or one for every operand of a value join that is a step itself.
    private static long firstSteps(String first, Dependencies dependencies) {
        if (VALUE_JOIN.matcher(first).find()) {
            var masked = MapperSafety.blankNonCode(first);

            return CauseHierarchies.topLevelArgs(masked,
                                                 masked,
                                                 masked.indexOf('('))
                                   .stream()
                                   .filter(arg -> dependencies.isStep(arg.raw()))
                                   .count();
        }

        return dependencies.isStep(first)
               ? 1
               : 0;
    }

    /// Record components and instance fields of the enclosing types, and the parameters of a step factory, those typed
    /// as data ([ValueTypes]) left out.
    private static Set<String> injected(Cursor root, Cursor method, ReturnedChain chain) {
        var values = ValueTypes.valueTypes(root);
        var enclosing = findAncestorPath(root, method).or(List.of());
        var components = enclosing.stream()
                                  .filter(FileTypeClassifier::isRecord)
                                  .flatMap(record -> dependencyComponents(record, values));
        var fields = enclosing.stream()
                              .filter(node -> node.kindIs(RuleKind.TYPE_KIND))
                              .filter(type -> !FileTypeClassifier.isInterface(type))
                              .flatMap(type -> instanceFieldNames(root, type, values));
        var parameters = chain.factory() && FileTypeClassifier.isStatic(root, method)
                         ? dependencyParameters(method, values)
                         : Stream.<String> empty();

        return Stream.of(components, fields, parameters)
                     .flatMap(names -> names)
                     .collect(Collectors.toSet());
    }

    private static Stream<String> dependencyComponents(Cursor record, ValueTypes values) {
        var data = childrenByRule(record, RuleKind.RECORD_DECL).stream()
                                 .flatMap(declaration -> childrenByRule(declaration, RuleKind.RECORD_COMPONENTS).stream())
                                 .flatMap(components -> childrenByRule(components, RuleKind.RECORD_COMP).stream())
                                 .filter(values::isDeclaredValue)
                                 .map(StepComposition::trailingName)
                                 .collect(Collectors.toSet());

        return CauseHierarchies.recordComponentNames(record)
                               .stream()
                               .filter(name -> !data.contains(name));
    }

    private static Stream<String> dependencyParameters(Cursor method, ValueTypes values) {
        var data = Stream.concat(findAll(method, RuleKind.PLAIN_PARAM).stream(),
                                 findAll(method, RuleKind.LAST_PARAM).stream())
                         .filter(values::isDeclaredValue)
                         .map(StepComposition::trailingName)
                         .collect(Collectors.toSet());

        return MethodShapeClassifier.paramNames(method)
                                    .stream()
                                    .filter(name -> !data.contains(name));
    }

    private static String trailingName(Cursor declaration) {
        var tokens = tokenTexts(declaration);

        return tokens.isEmpty()
               ? ""
               : tokens.getLast();
    }

    private static List<String> tokenTexts(Cursor node) {
        var tokens = node.cst().tokens();

        return IntStream.rangeClosed(node.firstTokenIdx(),
                                     node.lastTokenIdx())
                        .filter(index -> !tokens.isTrivia(index))
                        .mapToObj(index -> tokens.textAt(index)
                                                 .toString())
                        .toList();
    }

    private static Stream<String> instanceFieldNames(Cursor root, Cursor type, ValueTypes values) {
        return findAll(type, CstNodes::isFieldDecl).stream()
                      .filter(field -> FileTypeClassifier.directlyEncloses(root, type, field))
                      .filter(field -> !FileTypeClassifier.isStatic(root, field))
                      .filter(field -> !values.isDeclaredValue(field))
                      .flatMap(member -> findAll(member, RuleKind.VAR_DECL).stream())
                      .flatMap(declarator -> DECLARED_NAME.matcher(text(declarator))
                                                          .results()
                                                          .map(match -> match.group(1)));
    }

    /// The first operation of a chain (up to its first combinator) and the arguments of its dependent links.
    private record Segments(String first, List<String> dependent) {
        static Segments segments(ReturnedChain chain) {
            var head = MapperSafety.blankNonCode(chain.head());
            var ops = chain.ops().stream().map(MapperSafety::blankNonCode).toList();
            var dependent = new ArrayList<String>();
            var first = new StringBuilder(head);
            var dot = head.lastIndexOf('.');
            var absorbed = head.substring(dot + 1).trim();
            var index = 0;
            var combined = false;

            if (dot >= 0 && !ops.isEmpty() && ops.getFirst().startsWith("(") && isCombinator(absorbed)) {
                first.setLength(dot);
                combined = true;
                index = 1;
                if (DEPENDENT_LINKS.contains(absorbed)) {
                    dependent.add(ops.getFirst());
                }
            }

            for (; index < ops.size(); index++) {
                var op = ops.get(index);
                var name = LINK_NAME.matcher(op);
                var link = name.find()
                           ? name.group(1)
                           : "";

                combined = combined || isCombinator(link);
                if (!combined) {
                    first.append(op);
                } else if (DEPENDENT_LINKS.contains(link)) {
                    dependent.add(op.substring(op.indexOf('(')));
                }
            }

            return new Segments(first.toString(), dependent);
        }

        private static boolean isCombinator(String link) {
            return DEPENDENT_LINKS.contains(link) || TRANSFORM_LINKS.contains(link);
        }
    }

    /// The injected names and the patterns that read a call on one of them.
    private record Dependencies(List<Pattern> calls, List<Pattern> laterCalls) {
        static Dependencies dependencies(Set<String> names) {
            if (names.isEmpty()) {
                return new Dependencies(List.of(), List.of());
            }

            var dependency = "(?<![\\w$.])(?:this\\s*\\.\\s*)?(?:" + names.stream()
                                                                          .map(Pattern::quote)
                                                                          .collect(Collectors.joining("|"))
                           + ")(?![\\w$])";
            var reference = Pattern.compile(dependency + "\\s*(?:\\(\\s*\\))?\\s*::\\s*([A-Za-z_$][\\w$]*)");
            var call = dependency + "\\s*(?:\\(\\s*\\))?\\s*\\.\\s*([A-Za-z_$][\\w$]*)\\s*\\(";
            var passed = Pattern.compile("^\\(\\s*" + dependency + "\\s*\\)$");

            return new Dependencies(List.of(reference, Pattern.compile(call)),
                                    List.of(reference, Pattern.compile(call + "(?!\\s*\\))"), passed));
        }

        /// A `lift`, or any call on a dependency.
        boolean isStep(String code) {
            return LIFT_CALL.matcher(code).find() || matchesAny(calls, code);
        }

        /// A step of a later link: a zero-argument call reads like an accessor there and does not count.
        boolean isLaterStep(String code) {
            return LIFT_CALL.matcher(code).find() || matchesAny(laterCalls, code);
        }

        private static boolean matchesAny(List<Pattern> patterns, String code) {
            return patterns.stream()
                           .anyMatch(pattern -> pattern.matcher(code)
                                                       .results()
                                                       .anyMatch(Dependencies::isOperation));
        }

        /// A combinator on a held value (`name.map(..)`) is no call of a dependency; a passed dependency has no name.
        private static boolean isOperation(MatchResult match) {
            return match.groupCount() == 0 || !Segments.isCombinator(match.group(1));
        }
    }
}
