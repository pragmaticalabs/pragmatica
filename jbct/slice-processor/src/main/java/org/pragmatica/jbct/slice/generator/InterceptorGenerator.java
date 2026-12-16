// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.jbct.slice.generator;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import org.pragmatica.jbct.slice.generator.source.Code;
import org.pragmatica.jbct.slice.generator.source.SourceWriter;
import org.pragmatica.jbct.slice.generator.source.TypeRef;
import org.pragmatica.jbct.slice.model.DependencyModel;
import org.pragmatica.jbct.slice.model.KeyExtractorInfo;
import org.pragmatica.jbct.slice.model.MethodModel;
import org.pragmatica.jbct.slice.model.ResourceQualifierModel;
import org.pragmatica.jbct.slice.model.SliceModel;
import org.pragmatica.lang.Option;

import static org.pragmatica.jbct.slice.generator.NamingHelpers.lowercaseFirst;
import static org.pragmatica.jbct.slice.generator.NamingHelpers.capitalize;
import static org.pragmatica.jbct.slice.generator.SliceAdapterGenerator.effectiveParamType;


/// Generates the interceptor parts of a slice factory: collects the distinct method interceptors, provisions them and
/// wraps the slice factory call in them.
final class InterceptorGenerator {
    private InterceptorGenerator() {}

    /// Collect unique interceptor provisions across all methods, deduplicating by (type, config).
    ///
    /// The variable name derived from a qualifier is used verbatim as a lambda parameter in the
    /// generated factory, so the config section is sanitized into an identifier fragment first.
    /// Sanitization is lossy (`a-b` and `a_b` collapse), while deduplication still treats those
    /// as two distinct entries — hence issued names are tracked and de-collided with a numeric
    /// suffix. Both steps are required: without either, the generated source fails to compile.
    static List<InterceptorEntry> collectUniqueInterceptors(SliceModel model) {
        var seen = new LinkedHashMap<String, InterceptorEntry>();
        var issuedNames = new LinkedHashSet<String>();

        for (var method : model.methods()) {
            for (var interceptor : method.interceptors()) {
                var key = provisionKey(interceptor, method);

                if (!seen.containsKey(key)) {
                    var varName = issueUniqueName(variableNameFor(interceptor, method), issuedNames);

                    seen.put(key, new InterceptorEntry(varName, interceptor, method));
                }
            }
        }

        return new ArrayList<>(seen.values());
    }

    /// Identity of one provisioned interceptor instance.
    ///
    /// Interceptors are shared per `(type, config)` on purpose — one rate-limit bucket, one circuit
    /// breaker, one cache NAME across every method that names the section. A method carrying a
    /// `@Key` is the exception: the extractor is provisioned INTO the instance
    /// (`withKeyExtractor`), and an instance shared across methods captured the first method's
    /// extractor and applied it to every other method's request type (#279). So a key-bearing
    /// method gets its own instance; what is shared underneath (the named cache or store) is shared
    /// by the factory's registry, not by the generated variable.
    static String provisionKey(ResourceQualifierModel interceptor, MethodModel method) {
        return carriesKey(method)
               ? interceptor.deduplicationKey() + "#" + method.name()
               : interceptor.deduplicationKey();
    }

    private static boolean carriesKey(MethodModel method) {
        var singleKey = method.keyExtractor().isPresent();
        var multiParamKey = method.multiParamKeyParam().isPresent();

        return singleKey || multiParamKey;
    }

    /// Generated variable name: type + section, plus the method for a per-method instance.
    private static String variableNameFor(ResourceQualifierModel interceptor, MethodModel method) {
        var base = lowercaseFirst(interceptor.variableSafeName()) + "_" + interceptor.variableSafeConfigSection();

        return carriesKey(method)
               ? base + "_" + method.name()
               : base;
    }

    /// Returns `candidate` if unused, otherwise the first free `candidate_N` (N starting at 2).
    /// The chosen name is recorded in `issuedNames`.
    private static String issueUniqueName(String candidate, Set<String> issuedNames) {
        var name = candidate;
        var suffix = 2;

        while (!issuedNames.add(name)) {
            name = candidate + "_" + suffix++;
        }

        return name;
    }

    static void generateNonDirectAsyncFactoryCall(SourceWriter writer,
                                                  SliceModel model,
                                                  String factoryCall,
                                                  List<InterceptorEntry> interceptorEntries) {
        var hasInterceptors = model.hasMethodInterceptors();

        if (hasInterceptors) {
            // Open the wrapping chain
            switch (model.factoryReturnKind()) {
                case OPTION -> writer.line("return $L.toResult().map(impl -> {",
                                           factoryCall);
                case RESULT -> writer.line("return $L.map(impl -> {",
                                           factoryCall);
                case PROMISE -> writer.line("return $L.map(impl -> {",
                                            factoryCall);
                default -> throw new IllegalStateException("DIRECT should not reach here");
            }

            writer.indent();
            generateInterceptorWrapping(writer, model, interceptorEntries);
            writer.outdent();
            switch (model.factoryReturnKind()) {
                case RESULT, OPTION -> writer.line("}).async();");
                case PROMISE -> writer.line("});");
                default -> throw new IllegalStateException("DIRECT should not reach here");
            }
        } else {
            switch (model.factoryReturnKind()) {
                case RESULT -> writer.line("return $L.async();", factoryCall);
                case OPTION -> writer.line("return $L.toResult().async();",
                                           factoryCall);
                case PROMISE -> writer.line("return $L;", factoryCall);
                default -> throw new IllegalStateException("DIRECT should not reach here");
            }
        }
    }

    static void generateNoDepInterceptorBody(SourceWriter writer, SliceModel model, String sliceName) {
        if (model.factoryReturnKind() != SliceModel.FactoryReturnKind.DIRECT) {
            generateNonDirectNoDepInterceptorBody(writer, model, sliceName);

            return;
        }

        var factoryArgs = model.dependencies().stream().map(DependencyModel::parameterName).toList();

        writer.line("var impl = $L.$L($L);", sliceName, model.factoryMethodName(), String.join(", ", factoryArgs));
        writer.blank();
        // Generate wrapped functions
        for (var method : model.methods()) {
            writer.line(wrappedFunction(method));
        }

        writer.blank();
        writeWrapperConstruction(writer, model, sliceName);
        writer.line("return Promise.success(wrapped);");
    }

    private static void generateNonDirectNoDepInterceptorBody(SourceWriter writer, SliceModel model, String sliceName) {
        var factoryArgs = model.dependencies().stream().map(DependencyModel::parameterName).toList();
        var factoryCall = sliceName + "." + model.factoryMethodName() + "(" + String.join(", ", factoryArgs) + ")";
        // Open the chain
        switch (model.factoryReturnKind()) {
            case OPTION -> writer.line("return $L.toResult().map(impl -> {",
                                       factoryCall);
            case RESULT -> writer.line("return $L.map(impl -> {",
                                       factoryCall);
            case PROMISE -> writer.line("return $L.map(impl -> {",
                                        factoryCall);
            default -> throw new IllegalStateException("DIRECT should not reach here");
        }

        writer.indent();
        // Generate wrapped functions (deeper indent)
        for (var method : model.methods()) {
            writer.line(wrappedFunction(method));
        }

        writer.blank();
        writeWrapperConstruction(writer, model, sliceName);
        writer.line("return wrapped;");
        writer.outdent();
        // Close the chain
        switch (model.factoryReturnKind()) {
            case RESULT, OPTION -> writer.line("}).async();");
            case PROMISE -> writer.line("});");
            default -> throw new IllegalStateException("DIRECT should not reach here");
        }
    }

    /// Generate interceptor wrapping for each method, at the writer's current depth.
    /// Interceptors compose inside-out: last annotation = innermost, first = outermost.
    static void generateInterceptorWrapping(SourceWriter writer,
                                            SliceModel model,
                                            List<InterceptorEntry> allInterceptors) {
        // Build dedup key -> varName map
        var interceptorVarMap = new LinkedHashMap<String, String>();

        for (var ie : allInterceptors) {
            interceptorVarMap.put(provisionKey(ie.qualifier(), ie.firstMethod()),
                                  ie.varName());
        }

        for (var method : model.methods()) {
            if (method.hasInterceptors()) {
                writer.line("var $L = $L;", method.name() + "Wrapped", interceptedExpression(method, interceptorVarMap));
            } else {
                writer.line(wrappedFunction(method));
            }
        }

        writer.blank();
        writeWrapperConstruction(writer, model, model.simpleName());
        writer.line("return wrapped;");
    }

    /// The method's function wrapped by its interceptors, built inside-out from the last annotation to the first.
    private static String interceptedExpression(MethodModel method, Map<String, String> interceptorVarMap) {
        var interceptors = method.interceptors();
        var expression = method.hasNoParams()
                         ? "(Unit _unit) -> impl." + method.name() + "()"
                         : method.hasSingleParam()
                           ? "impl::" + method.name()
                           : "(" + requestRecordName(method)
                            + " req) -> impl." + method.name()
                            + "(" + requestArgList(method)
                            + ")";

        for (int i = interceptors.size() - 1; i >= 0; i--) {
            var icVarName = interceptorVarMap.get(provisionKey(interceptors.get(i), method));

            expression = icVarName + ".intercept(" + expression + ")";
        }

        return expression;
    }

    /// The statement declaring the method's function, `Fn1<Promise<Response>, Request> nameWrapped = ...;`, with the
    /// method called directly on `impl`.
    private static Code wrappedFunction(MethodModel method) {
        var initializer = method.hasNoParams()
                          ? "_unit -> impl." + method.name() + "()"
                          : method.hasSingleParam()
                            ? "impl::" + method.name()
                            : "req -> impl." + method.name() + "(" + requestArgList(method) + ")";

        return Code.of("Fn1<Promise<$T>, $C> $L = $L;",
                       TypeRef.of(method.responseType()),
                       effectiveParamType(method),
                       method.name() + "Wrapped",
                       initializer);
    }

    private static void writeWrapperConstruction(SourceWriter writer, SliceModel model, String sliceName) {
        var wrappedArgs = model.methods().stream().map(m -> m.name() + "Wrapped").toList();

        writer.line("$L wrapped = new $L($L);", sliceName, sliceName + "Wrapper", String.join(", ", wrappedArgs));
    }

    private static String requestRecordName(MethodModel method) {
        return capitalize(method.name()) + "Request";
    }

    private static String requestArgList(MethodModel method) {
        return method.parameters()
                     .stream()
                     .map(p -> "req." + p.name() + "()")
                     .collect(Collectors.joining(", "));
    }

    /// Generate interceptor provisioning call with optional ProvisioningContext.
    static Code generateInterceptorProvideCall(InterceptorEntry entry) {
        var qualifier = entry.qualifier();
        var typeName = TypeRef.of(qualifier.resourceType());

        return findKeyInfoForInterceptor(entry).fold(() -> Code.of("ctx.resources().provide($T.class, $S)",
                                                                   typeName,
                                                                   qualifier.configSection()),
                                                     ki -> generateProvideWithContext(qualifier.configSection(),
                                                                                      ki,
                                                                                      entry.firstMethod(),
                                                                                      typeName));
    }

    /// A multi-line expression: its continuation lines carry their absolute indentation, as the text of a [Code] is
    /// copied verbatim and only its first line is indented by the writer.
    private static Code generateProvideWithContext(String configSection,
                                                   KeyExtractorInfo ki,
                                                   MethodModel method,
                                                   TypeRef typeName) {
        var keyType = TypeRef.of(ki.keyType());

        return Code.of("ctx.resources().provide($T.class, $S,\n"
                      + "                ProvisioningContext.provisioningContext()\n"
                      + "                    .withTypeToken(new TypeToken<$T>() {})\n"
                      + "                    .withTypeToken(new TypeToken<$T>() {})\n"
                      + "                    .withKeyExtractor((Fn1<$T, $C>) $L))",
                       typeName,
                       configSection,
                       keyType,
                       TypeRef.of(method.responseType()),
                       keyType,
                       effectiveParamType(method),
                       ki.extractorExpression());
    }

    /// The key extractor of the method this entry was provisioned FOR — its own, never another
    /// method's. A key-bearing method has its own entry (see [#provisionKey]); an entry shared by
    /// key-less methods has none to offer.
    private static Option<KeyExtractorInfo> findKeyInfoForInterceptor(InterceptorEntry entry) {
        var method = entry.firstMethod();

        if (method.keyExtractor().isPresent()) {
            return method.keyExtractor();
        }
        // Check multi-param key resolution — use simple record name (inner record of factory class)
        if (method.multiParamKeyParam().isPresent()) {
            var keyParam = method.multiParamKeyParam().expect("checked with isPresent above");

            return KeyExtractorInfo.single(keyParam.type().toString(),
                                           keyParam.name(),
                                           requestRecordName(method))
                                   .fold(_ -> Option.none(),
                                         Option::some);
        }

        return Option.none();
    }
}
