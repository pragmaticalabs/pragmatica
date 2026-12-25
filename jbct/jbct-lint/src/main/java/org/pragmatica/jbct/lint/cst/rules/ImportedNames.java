package org.pragmatica.jbct.lint.cst.rules;

import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.pragmatica.jbct.lint.cst.filetype.FileTypeClassifier;
import org.pragmatica.jbct.lint.cst.shape.MethodShapeClassifier;
import org.pragmatica.jbct.parser.Cursor;
import org.pragmatica.jbct.parser.RuleKind;
import org.pragmatica.lang.Option;

import static org.pragmatica.jbct.parser.CstNodes.*;
import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.option;


/// The simple names the single imports of a file bind, type and static member alike, and the declarations of the file
/// that take such a name over: a declared type any of them, a declared method a statically imported method, a declared
/// variable a statically imported field. Names of on-demand imports are unknown and are not here.
record ImportedNames(Map<String, Binding> bindings, Set<String> types, Set<String> methods, Set<String> variables) {
    private static final String ON_DEMAND = ".*";
    private static final String STATIC_DECLARATION = "importstatic";
    private static final Pattern LEADING_NAME = Pattern.compile("^\\s*([A-Za-z_$][\\w$]*)");
    private static final Pattern TRAILING_NAME = Pattern.compile("([A-Za-z_$][\\w$]*)(?:\\s*\\[\\s*\\])*\\s*$");
    private static final Pattern ANY_NAME = Pattern.compile("([A-Za-z_$][\\w$]*)");

    private static final Pattern ANNOTATION = Pattern.compile("@[\\w$.]+\\s*(?:\\([^)]*\\))?");

    record Binding(String qualifiedName, boolean staticMember) {
        static Binding binding(String qualifiedName, boolean staticMember) {
            return new Binding(qualifiedName, staticMember);
        }
    }

    static ImportedNames importedNames(Cursor root) {
        var bindings = findAll(root, RuleKind.IMPORT_DECL).stream()
                              .map(ImportedNames::bindingOf)
                              .filter(binding -> !binding.qualifiedName()
                                                         .endsWith(ON_DEMAND))
                              .collect(Collectors.toMap(binding -> simpleName(binding.qualifiedName()),
                                                        binding -> binding,
                                                        (first, _) -> first));

        return new ImportedNames(bindings, typesOf(root), methodsOf(root), variablesOf(root));
    }

    /// The import that gives `name` its meaning here; none when no single import binds it or the file takes it over.
    /// `called` says an argument list follows the name.
    Option<Binding> bindingFor(String name, boolean called) {
        return types.contains(name)
               ? none()
               : option(bindings.get(name)).filter(binding -> !isShadowed(binding, name, called));
    }

    private boolean isShadowed(Binding binding, String name, boolean called) {
        return binding.staticMember() && (called
                                          ? methods
                                          : variables).contains(name);
    }

    private static Binding bindingOf(Cursor importDecl) {
        return Binding.binding(ArchSupport.importBody(text(importDecl)),
                               tokenText(importDecl).startsWith(STATIC_DECLARATION));
    }

    private static String simpleName(String qualifiedName) {
        return qualifiedName.substring(qualifiedName.lastIndexOf('.') + 1);
    }

    static Set<String> typesOf(Cursor root) {
        return findAll(root, RuleKind.TYPE_KIND).stream()
                      .map(FileTypeClassifier::declaredName)
                      .collect(Collectors.toSet());
    }

    private static Set<String> methodsOf(Cursor root) {
        return findAllMethods(root).stream()
                             .map(FileTypeClassifier::methodName)
                             .collect(Collectors.toSet());
    }

    private static Set<String> variablesOf(Cursor root) {
        var declarators = names(root,
                                LEADING_NAME,
                                RuleKind.VAR_DECL,
                                RuleKind.LOCAL_VAR_DECL,
                                RuleKind.INTERFACE_VAR_DECL);
        var parameters = names(root,
                               TRAILING_NAME,
                               RuleKind.PLAIN_PARAM,
                               RuleKind.LAST_PARAM,
                               RuleKind.RECORD_COMP,
                               RuleKind.TYPED_LAMBDA_PARAM,
                               RuleKind.TOP_TYPE_PATTERN);
        var lambdaNames = names(root, ANY_NAME, RuleKind.LAMBDA_PARAMS);
        var afterType = namesAfterType(root,
                                       RuleKind.FOR_CTRL,
                                       RuleKind.RESOURCE,
                                       RuleKind.CATCH,
                                       RuleKind.TYPE_PATTERN);
        var constants = findAll(root, RuleKind.ENUM_CONST).stream()
                               .flatMap(node -> matches(LEADING_NAME,
                                                        ANNOTATION.matcher(text(node)).replaceAll(" ")));

        return Stream.of(declarators, parameters, lambdaNames, afterType, constants)
                     .flatMap(found -> found)
                     .collect(Collectors.toSet());
    }

    /// For-each variables, resources, catch parameters and record pattern bindings: the name after the declared type.
    private static Stream<String> namesAfterType(Cursor root, RuleKind... kinds) {
        return Stream.of(kinds)
                     .flatMap(kind -> findAll(root, kind).stream())
                     .flatMap(ImportedNames::nameAfterType);
    }

    private static Stream<String> nameAfterType(Cursor node) {
        return children(node).stream()
                       .filter(child -> isRule(child, RuleKind.TYPE) || isRule(child, RuleKind.LOCAL_VAR_TYPE))
                       .reduce((_, last) -> last)
                       .stream()
                       .flatMap(type -> matches(LEADING_NAME,
                                                text(node).substring(type.spanEnd() - node.spanStart())));
    }

    private static Stream<String> names(Cursor root, Pattern pattern, RuleKind... kinds) {
        return Stream.of(kinds)
                     .flatMap(kind -> findAll(root, kind).stream())
                     .flatMap(node -> matches(pattern,
                                              text(node)));
    }

    private static Stream<String> matches(Pattern pattern, String code) {
        return pattern.matcher(code)
                      .results()
                      .map(match -> match.group(1));
    }
}
