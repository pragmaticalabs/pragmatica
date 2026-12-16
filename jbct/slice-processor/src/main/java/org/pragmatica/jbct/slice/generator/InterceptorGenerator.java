// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.jbct.slice.generator;

import java.io.PrintWriter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import org.pragmatica.jbct.slice.generator.source.ImportTracker;
import org.pragmatica.jbct.slice.model.DependencyModel;
import org.pragmatica.jbct.slice.model.KeyExtractorInfo;
import org.pragmatica.jbct.slice.model.MethodModel;
import org.pragmatica.jbct.slice.model.ResourceQualifierModel;
import org.pragmatica.jbct.slice.model.SliceModel;
import org.pragmatica.lang.Option;

import static org.pragmatica.jbct.slice.generator.NamingHelpers.escapeJavaString;
import static org.pragmatica.jbct.slice.generator.NamingHelpers.lowercaseFirst;
import static org.pragmatica.jbct.slice.generator.NamingHelpers.capitalize;
import static org.pragmatica.jbct.slice.generator.SliceAdapterGenerator.effectiveParamTypeString;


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

    static void generateNonDirectAsyncFactoryCall(PrintWriter out,
                                                  SliceModel model,
                                                  String factoryCall,
                                                  List<InterceptorEntry> interceptorEntries,
                                                  ImportTracker importTracker) {
        var hasInterceptors = model.hasMethodInterceptors();

        if (hasInterceptors) {
            // Open the wrapping chain
            switch (model.factoryReturnKind()) {
                case OPTION -> out.println("            return " + factoryCall + ".toResult().map(impl -> {");
                case RESULT -> out.println("            return " + factoryCall + ".map(impl -> {");
                case PROMISE -> out.println("            return " + factoryCall + ".map(impl -> {");
                default -> throw new IllegalStateException("DIRECT should not reach here");
            }

            generateInterceptorWrapping(out, model, interceptorEntries, "                ", importTracker);
            switch (model.factoryReturnKind()) {
                case RESULT, OPTION -> out.println("            }).async();");
                case PROMISE -> out.println("            });");
                default -> throw new IllegalStateException("DIRECT should not reach here");
            }
        } else {
            switch (model.factoryReturnKind()) {
                case RESULT -> out.println("            return " + factoryCall + ".async();");
                case OPTION -> out.println("            return " + factoryCall + ".toResult().async();");
                case PROMISE -> out.println("            return " + factoryCall + ";");
                default -> throw new IllegalStateException("DIRECT should not reach here");
            }
        }
    }

    static void generateNoDepInterceptorBody(PrintWriter out,
                                             SliceModel model,
                                             String sliceName,
                                             ImportTracker importTracker) {
        if (model.factoryReturnKind() != SliceModel.FactoryReturnKind.DIRECT) {
            generateNonDirectNoDepInterceptorBody(out, model, sliceName, importTracker);

            return;
        }

        var wrapperName = sliceName + "Wrapper";
        var factoryArgs = model.dependencies().stream().map(DependencyModel::parameterName).toList();

        out.println("        var impl = " + sliceName
                   + "." + model.factoryMethodName()
                   + "(" + String.join(", ", factoryArgs)
                   + ");");
        out.println();
        // Generate wrapped functions
        for (var method : model.methods()) {
            var wrappedVar = method.name() + "Wrapped";
            var responseType = importTracker.use(method.responseType().toString());
            var effectiveType = effectiveParamTypeString(method, model, importTracker);

            if (method.hasNoParams()) {
                out.println("        Fn1<Promise<" + responseType
                           + ">, Unit> " + wrappedVar
                           + " = _unit -> impl." + method.name()
                           + "();");
            } else if (method.hasSingleParam()) {
                out.println("        Fn1<Promise<" + responseType
                           + ">, " + effectiveType
                           + "> " + wrappedVar
                           + " = impl::" + method.name()
                           + ";");
            } else {
                var requestRecordName = capitalize(method.name()) + "Request";
                var argList = method.parameters()
                                    .stream()
                                    .map(p -> "req." + p.name() + "()")
                                    .collect(Collectors.joining(", "));

                out.println("        Fn1<Promise<" + responseType
                           + ">, " + requestRecordName
                           + "> " + wrappedVar
                           + " = req -> impl." + method.name()
                           + "(" + argList
                           + ");");
            }
        }

        out.println();
        var wrappedArgs = model.methods().stream().map(m -> m.name() + "Wrapped").toList();

        out.println("        " + sliceName
                   + " wrapped = new " + wrapperName
                   + "(" + String.join(", ", wrappedArgs)
                   + ");");
        out.println("        return Promise.success(wrapped);");
    }

    private static void generateNonDirectNoDepInterceptorBody(PrintWriter out,
                                                              SliceModel model,
                                                              String sliceName,
                                                              ImportTracker importTracker) {
        var wrapperName = sliceName + "Wrapper";
        var factoryArgs = model.dependencies().stream().map(DependencyModel::parameterName).toList();
        var factoryCall = sliceName + "." + model.factoryMethodName() + "(" + String.join(", ", factoryArgs) + ")";
        // Open the chain
        switch (model.factoryReturnKind()) {
            case OPTION -> out.println("        return " + factoryCall + ".toResult().map(impl -> {");
            case RESULT -> out.println("        return " + factoryCall + ".map(impl -> {");
            case PROMISE -> out.println("        return " + factoryCall + ".map(impl -> {");
            default -> throw new IllegalStateException("DIRECT should not reach here");
        }
        // Generate wrapped functions (deeper indent)
        for (var method : model.methods()) {
            var wrappedVar = method.name() + "Wrapped";
            var responseType = importTracker.use(method.responseType().toString());
            var effectiveType = effectiveParamTypeString(method, model, importTracker);

            if (method.hasNoParams()) {
                out.println("            Fn1<Promise<" + responseType
                           + ">, Unit> " + wrappedVar
                           + " = _unit -> impl." + method.name()
                           + "();");
            } else if (method.hasSingleParam()) {
                out.println("            Fn1<Promise<" + responseType
                           + ">, " + effectiveType
                           + "> " + wrappedVar
                           + " = impl::" + method.name()
                           + ";");
            } else {
                var requestRecordName = capitalize(method.name()) + "Request";
                var argList = method.parameters()
                                    .stream()
                                    .map(p -> "req." + p.name() + "()")
                                    .collect(Collectors.joining(", "));

                out.println("            Fn1<Promise<" + responseType
                           + ">, " + requestRecordName
                           + "> " + wrappedVar
                           + " = req -> impl." + method.name()
                           + "(" + argList
                           + ");");
            }
        }

        out.println();
        var wrappedArgs = model.methods().stream().map(m -> m.name() + "Wrapped").toList();

        out.println("            " + sliceName
                   + " wrapped = new " + wrapperName
                   + "(" + String.join(", ", wrappedArgs)
                   + ");");
        out.println("            return wrapped;");
        // Close the chain
        switch (model.factoryReturnKind()) {
            case RESULT, OPTION -> out.println("        }).async();");
            case PROMISE -> out.println("        });");
            default -> throw new IllegalStateException("DIRECT should not reach here");
        }
    }

    /// Generate interceptor wrapping for each method.
    /// Interceptors compose inside-out: last annotation = innermost, first = outermost.
    static void generateInterceptorWrapping(PrintWriter out,
                                            SliceModel model,
                                            List<InterceptorEntry> allInterceptors,
                                            String indent,
                                            ImportTracker importTracker) {
        var wrapperName = model.simpleName() + "Wrapper";
        // Build dedup key -> varName map
        var interceptorVarMap = new LinkedHashMap<String, String>();

        for (var ie : allInterceptors) {
            interceptorVarMap.put(provisionKey(ie.qualifier(), ie.firstMethod()),
                                  ie.varName());
        }

        for (var method : model.methods()) {
            var wrappedVar = method.name() + "Wrapped";

            if (method.hasInterceptors()) {
                // Build interceptor chain inside-out
                var interceptors = method.interceptors();
                String expression;

                if (method.hasNoParams()) {
                    expression = "(Unit _unit) -> impl." + method.name() + "()";
                } else if (method.hasSingleParam()) {
                    expression = "impl::" + method.name();
                } else {
                    var requestRecordName = capitalize(method.name()) + "Request";
                    var argList = method.parameters()
                                        .stream()
                                        .map(p -> "req." + p.name() + "()")
                                        .collect(Collectors.joining(", "));

                    expression = "(" + requestRecordName + " req) -> impl." + method.name() + "(" + argList + ")";
                }

                for (int i = interceptors.size() - 1; i >= 0; i--) {
                    var ic = interceptors.get(i);
                    var icVarName = interceptorVarMap.get(provisionKey(ic, method));

                    expression = icVarName + ".intercept(" + expression + ")";
                }

                out.println(indent + "var " + wrappedVar + " = " + expression + ";");
            } else {
                var responseType = importTracker.use(method.responseType().toString());
                var effectiveType = effectiveParamTypeString(method, model, importTracker);

                if (method.hasNoParams()) {
                    out.println(indent
                               + "Fn1<Promise<" + responseType
                               + ">, Unit> " + wrappedVar
                               + " = _unit -> impl." + method.name()
                               + "();");
                } else if (method.hasSingleParam()) {
                    out.println(indent
                               + "Fn1<Promise<" + responseType
                               + ">, " + effectiveType
                               + "> " + wrappedVar
                               + " = impl::" + method.name()
                               + ";");
                } else {
                    var requestRecordName = capitalize(method.name()) + "Request";
                    var argList = method.parameters()
                                        .stream()
                                        .map(p -> "req." + p.name() + "()")
                                        .collect(Collectors.joining(", "));

                    out.println(indent
                               + "Fn1<Promise<" + responseType
                               + ">, " + requestRecordName
                               + "> " + wrappedVar
                               + " = req -> impl." + method.name()
                               + "(" + argList
                               + ");");
                }
            }
        }

        out.println();
        var wrappedArgs = model.methods().stream().map(m -> m.name() + "Wrapped").toList();

        out.println(indent + model.simpleName()
                   + " wrapped = new " + wrapperName
                   + "(" + String.join(", ", wrappedArgs)
                   + ");");
        out.println(indent + "return wrapped;");
    }

    /// Generate interceptor provisioning call with optional ProvisioningContext.
    static String generateInterceptorProvideCall(InterceptorEntry entry,
                                                 SliceModel model,
                                                 ImportTracker importTracker) {
        var qualifier = entry.qualifier();
        var configSection = escapeJavaString(qualifier.configSection());
        var typeName = importTracker.use(qualifier.resourceType().toString());

        return findKeyInfoForInterceptor(entry).fold(() -> "ctx.resources().provide(" + typeName
                                                          + ".class, \"" + configSection
                                                          + "\")",
                                                     ki -> generateProvideWithContext(configSection,
                                                                                      ki,
                                                                                      entry.firstMethod(),
                                                                                      model,
                                                                                      importTracker,
                                                                                      typeName));
    }

    private static String generateProvideWithContext(String configSection,
                                                     KeyExtractorInfo ki,
                                                     MethodModel method,
                                                     SliceModel model,
                                                     ImportTracker importTracker,
                                                     String typeName) {
        var paramType = effectiveParamTypeString(method, model, importTracker);
        var responseType = importTracker.use(method.responseType().toString());

        return "ctx.resources().provide(" + typeName
             + ".class, \"" + configSection
             + "\",\n"
             + "                ProvisioningContext.provisioningContext()\n"
             + "                    .withTypeToken(new TypeToken<" + importTracker.use(ki.keyType())
             + ">() {})\n"
             + "                    .withTypeToken(new TypeToken<" + responseType
             + ">() {})\n"
             + "                    .withKeyExtractor((Fn1<" + importTracker.use(ki.keyType())
             + ", " + paramType
             + ">) " + ki.extractorExpression()
             + "))";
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
            var requestRecordName = capitalize(method.name()) + "Request";

            return KeyExtractorInfo.single(keyParam.type().toString(),
                                           keyParam.name(),
                                           requestRecordName)
                                   .fold(_ -> Option.none(),
                                         Option::some);
        }

        return Option.none();
    }
}
