// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.jbct.slice.generator;

import javax.annotation.processing.Filer;
import javax.annotation.processing.ProcessingEnvironment;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.Modifier;
import javax.lang.model.element.TypeElement;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.ExecutableType;
import javax.lang.model.type.TypeMirror;
import javax.lang.model.util.Elements;
import javax.lang.model.util.Types;
import javax.tools.Diagnostic;
import javax.tools.JavaFileObject;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import org.pragmatica.jbct.slice.BuildInfo;
import org.pragmatica.jbct.slice.model.AnnotatedComponent;
import org.pragmatica.jbct.slice.model.DependencyModel;
import org.pragmatica.jbct.slice.model.KeyExtractorInfo;
import org.pragmatica.jbct.slice.model.MethodModel;
import org.pragmatica.jbct.slice.model.MethodModel.MethodParameterInfo;
import org.pragmatica.jbct.slice.model.PlainInterfaceModel;
import org.pragmatica.jbct.slice.model.ResolvedTopicConstant;
import org.pragmatica.jbct.slice.model.ResourceQualifierModel;
import org.pragmatica.jbct.slice.model.SliceModel;
import org.pragmatica.jbct.slice.topic.MessageContextRule;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.serialization.binary.codegen.BinaryBodyEmitter;
import org.pragmatica.serialization.binary.codegen.BinaryBodyEmitter.FieldKind;


/// Generates factory class for slice instantiation.
///
/// Generated factory contains:
///
///   - `create(SliceCreationContext)` - returns typed slice instance
///   - `createSlice(SliceCreationContext)` - returns Slice for Aether runtime
///
///
/// Slice dependencies get local proxy records that delegate to ctx.invoker().
/// Resource dependencies (annotated with @ResourceQualifier) use ctx.resources().provide().
/// Method interceptors (annotations with @ResourceQualifier on methods) use ctx.resources().provide()
/// and compose via interceptor.intercept(impl::method).
public class FactoryClassGenerator {
    /// Carrier the runtime hands a context-carrying subscriber (#386 D5): the adapter accepts it,
    /// unpacks it, and invokes the user method with `(T event, MessageContext context)`.
    private static final String CONTEXTUAL_EVENT_TYPE = "org.pragmatica.aether.slice.topic.ContextualEvent";
    private static final String CALLER_REQUEST_TYPE = "org.pragmatica.aether.slice.CallerRequest";

    private boolean terraTarget() {
        return "terra".equals(processingEnv.getOptions().get("slice.target"));
    }

    private final ProcessingEnvironment processingEnv;
    private final Filer filer;
    private final Elements elements;
    private final Types types;
    private final DependencyVersionResolver versionResolver;

    public FactoryClassGenerator(ProcessingEnvironment processingEnv,
                                 Filer filer,
                                 Elements elements,
                                 Types types,
                                 DependencyVersionResolver versionResolver) {
        this.processingEnv = processingEnv;
        this.filer = filer;
        this.elements = elements;
        this.types = types;
        this.versionResolver = versionResolver;
    }

    public Result<Unit> generate(SliceModel model) {
        return generate(model, Map.of());
    }

    /// Generate the slice factory, wrapping any publisher whose `@ResourceQualifier(config = ...)`
    /// resolved to a single-source `Topic<T>` constant in a `TypedPublisher` bound to that constant
    /// (#396). `publisherBindings` is keyed by the publisher's `config` identifier.
    public Result<Unit> generate(SliceModel model, Map<String, ResolvedTopicConstant> publisherBindings) {
        return generate(model, publisherBindings, false);
    }

    /// As [#generate(SliceModel, Map)]; `hasRoutes` says the slice has HTTP routes, whose JSON codec settings
    /// (`[json]`, #2378) the factory then provisions implicitly: `provide(JsonCodecSettings.class, "json")` beside
    /// `create()`, the adapter's `jsonCodecSettings()` returning that live handle, and a `json` branch in
    /// `notifyConfigUpdate` refreshing it on a committed change. Never for the Terra target, which does not load
    /// this factory.
    public Result<Unit> generate(SliceModel model,
                                 Map<String, ResolvedTopicConstant> publisherBindings,
                                 boolean hasRoutes) {
        var jsonSettings = hasRoutes && !terraTarget();

        try {
            var factoryName = model.simpleName() + "Factory";
            var qualifiedName = model.packageName() + "." + factoryName;
            JavaFileObject file = filer.createSourceFile(qualifiedName);

            try (var writer = new PrintWriter(file.openWriter())) {
                generateFactoryClass(writer, model, factoryName, publisherBindings, jsonSettings);
            }

            return Result.unitResult();
        } catch (Exception e) {
            return Causes.cause("Failed to generate factory class: " + e.getClass()
                                                                        .getSimpleName()
                               + ": " + e.getMessage()).result();
        }
    }

    private void generateFactoryClass(PrintWriter out,
                                      SliceModel model,
                                      String factoryName,
                                      Map<String, ResolvedTopicConstant> publisherBindings,
                                      boolean jsonSettings) {
        var sliceName = model.simpleName();
        var basePackage = model.packageName();
        var importTracker = new ImportTracker(basePackage);
        // Resolve all dependencies
        var allDeps = model.dependencies().stream().map(versionResolver::resolve).toList();
        // Cache proxy methods per dependency to avoid repeated lookups
        var proxyMethodsCache = new LinkedHashMap<String, List<ProxyMethodInfo>>();

        for (var dep : allDeps) {
            if (!terraTarget() && dep.isSliceDependency()) {
                proxyMethodsCache.put(dep.interfaceQualifiedName(), collectProxyMethods(dep));
            }
        }
        // Phase 1: Generate body into buffer, collecting imports
        var bodyBuffer = new StringWriter();
        var bodyOut = new PrintWriter(bodyBuffer);
        // Register standard imports
        importTracker.use("org.pragmatica.lang.Promise");
        importTracker.use("org.pragmatica.lang.Unit");
        if (terraTarget()) {
            importTracker.use("org.pragmatica.terra.TerraContext");
        } else {
            importTracker.use("org.pragmatica.aether.slice.MethodHandle");
            importTracker.use("org.pragmatica.aether.slice.MethodName");
            importTracker.use("org.pragmatica.aether.slice.Slice");
            importTracker.use("org.pragmatica.aether.slice.SliceCreationContext");
            importTracker.use("org.pragmatica.aether.slice.SliceMethod");
            importTracker.use("org.pragmatica.lang.type.TypeToken");
            importTracker.use("org.pragmatica.aether.slice.ResourceProviderFacade");
            importTracker.use("org.pragmatica.serialization.SliceCodec");
        }

        if (model.hasMethodInterceptors() || model.dependencies()
                                                  .stream()
                                                  .anyMatch(dep -> dep.isPublisher() || dep.isStreamResource())) {
            importTracker.use("org.pragmatica.lang.type.TypeToken");
            importTracker.use("org.pragmatica.aether.slice.ProvisioningContext");
            importTracker.use("org.pragmatica.lang.Functions.Fn1");
        }

        if (!publisherBindings.isEmpty()) {
            importTracker.use("org.pragmatica.aether.slice.topic.TypedPublisher");
        }

        if (hasMultiParamMethods(model)) {
            importTracker.use("org.pragmatica.lang.Functions.Fn1");
        }

        importTracker.use("java.util.List");
        if (jsonSettings) {
            importTracker.use("org.pragmatica.aether.slice.JsonCodecSettings");
            importTracker.use("org.pragmatica.aether.slice.ConfigFacade");
        }

        if (allDeps.stream().anyMatch(DependencyModel::isConfigurationSection) || model.hasConfigUpdateSubscriptions()) {
            importTracker.use("org.pragmatica.aether.slice.ConfigFacade");
            importTracker.use("org.pragmatica.lang.Result");
        }

        if (model.hasConfigUpdateSubscriptions()) {
            importTracker.use("org.slf4j.Logger");
            importTracker.use("org.slf4j.LoggerFactory");
        }
        // Register dependency imports
        for (var dep : allDeps) {
            if (!dep.interfacePackage().equals(basePackage)) {
                importTracker.use(dep.importName());
            }
        }
        // Class declaration
        bodyOut.println("/**");
        bodyOut.println(" * Factory for " + sliceName + " slice.");
        bodyOut.println(" * Generated by slice-processor " + BuildInfo.VERSION
                       + " from @Slice " + model.qualifiedName()
                       + " - do not edit manually.");
        bodyOut.println(" * A compile error in this file originates from the shape of that slice; fix the slice, not this file.");
        bodyOut.println(" */");
        bodyOut.println("public final class " + factoryName + " {");
        bodyOut.println("    private " + factoryName + "() {}");
        bodyOut.println();
        // Request records for multi-param methods (public inner records of factory class)
        generateRequestRecords(bodyOut, model, importTracker);
        generateProxyRequestRecords(bodyOut, proxyMethodsCache, importTracker);
        // create() method
        generateCreateMethod(bodyOut, model, allDeps, proxyMethodsCache, importTracker, publisherBindings);
        bodyOut.println();
        // createSlice() method
        if (!terraTarget()) {
            generateCreateSliceMethod(bodyOut, model, proxyMethodsCache, importTracker, jsonSettings);
        }
        // notifyConfigUpdate() method (only if config update methods or JSON codec settings exist)
        if (model.hasConfigUpdateSubscriptions() || jsonSettings) {
            bodyOut.println();
            generateNotifyConfigUpdateMethod(bodyOut, model, importTracker, jsonSettings);
        }

        bodyOut.println("}");
        bodyOut.flush();
        // Phase 2: Assemble output — package, imports, body
        out.println("package " + basePackage + ";");
        out.println();
        for (var importLine : importTracker.imports()) {
            out.println("import " + importLine + ";");
        }

        out.println();
        out.print(bodyBuffer);
    }

    private boolean hasMultiParamMethods(SliceModel model) {
        return model.methods()
                    .stream()
                    .anyMatch(MethodModel::hasMultipleParams);
    }

    private void generateRequestRecords(PrintWriter out, SliceModel model, ImportTracker importTracker) {
        for (var method : model.methods()) {
            if (method.hasMultipleParams()) {
                generateRequestRecord(out, method, importTracker);
                out.println();
            }

            if (hasWireRequestRecord(method)) {
                generateWireRequestRecord(out, method, importTracker);
                out.println();
            }
        }
    }

    /// #2157: a method called on its caller's behalf whose payload still has two or more parameters (the business
    /// record and `RequestHeaders`) is encoded as a record of exactly those, without the security parameters.
    private boolean hasWireRequestRecord(MethodModel method) {
        return method.takesCaller() && method.wireParameters()
                                             .size() > 1;
    }

    private String wireRequestRecordName(MethodModel method) {
        return capitalize(method.name()) + "WireRequest";
    }

    private void generateWireRequestRecord(PrintWriter out, MethodModel method, ImportTracker importTracker) {
        var components = method.wireParameters()
                               .stream()
                               .map(p -> importTracker.use(p.type().toString()) + " " + p.name())
                               .collect(Collectors.joining(", "));

        out.println("    public record " + wireRequestRecordName(method) + "(" + components + ") {}");
    }

    /// The records a dependency proxy encodes a multi-parameter payload as. They are factory-level, not local to the
    /// proxy, because the slice's codec must name them: each is registered under the tag of the record the callee's
    /// factory decodes that payload as ([ProxyMethodInfo#receiverRecordName]), with the same components in the same
    /// order, so the bytes the caller writes are the bytes the callee reads (#2157 A6-1).
    private void generateProxyRequestRecords(PrintWriter out,
                                             Map<String, List<ProxyMethodInfo>> proxyMethodsCache,
                                             ImportTracker importTracker) {
        for (var methods : proxyMethodsCache.values()) {
            for (var method : methods) {
                if (method.hasPayloadRecord()) {
                    var reqComponents = method.wireParams()
                                              .stream()
                                              .map(p -> importTracker.use(p.type()) + " " + p.name())
                                              .collect(Collectors.joining(", "));

                    out.println("    record " + method.requestRecordName() + "(" + reqComponents + ") {}");
                    out.println();
                }
            }
        }
    }

    private void generateRequestRecord(PrintWriter out, MethodModel method, ImportTracker importTracker) {
        var recordName = capitalize(method.name()) + "Request";
        var components = method.parameters()
                               .stream()
                               .map(p -> importTracker.use(p.type().toString()) + " " + p.name())
                               .collect(Collectors.joining(", "));

        out.println("    public record " + recordName + "(" + components + ") {}");
    }

    private void generateCreateMethod(PrintWriter out,
                                      SliceModel model,
                                      List<DependencyModel> allDeps,
                                      Map<String, List<ProxyMethodInfo>> proxyMethodsCache,
                                      ImportTracker importTracker,
                                      Map<String, ResolvedTopicConstant> publisherBindings) {
        var sliceName = model.simpleName();
        var methodName = lowercaseFirst(sliceName);
        // Split dependencies: resource deps, slice deps (get proxy records), plain interface deps
        var resourceDeps = allDeps.stream().filter(DependencyModel::isResource).toList();
        var sliceDeps = allDeps.stream().filter(DependencyModel::isSliceDependency).toList();
        var plainDeps = allDeps.stream().filter(DependencyModel::isPlainInterface).toList();

        out.println("    public static Promise<" + sliceName
                   + "> " + methodName
                   + "(" + (terraTarget()
                            ? "TerraContext"
                            : "SliceCreationContext")
                   + " ctx) {");
        // Generate local proxy records ONLY for slice dependencies
        for (var dep : terraTarget()
                       ? List.<DependencyModel> of()
                       : sliceDeps) {
            generateLocalProxyRecord(out, dep, proxyMethodsCache, importTracker);
            out.println();
        }
        // Generate wrapper record if method interceptors are present
        if (model.hasMethodInterceptors()) {
            generateWrapperRecord(out, model, importTracker);
            out.println();
        }
        // Build the creation chain
        generateCreationChain(out,
                              model,
                              resourceDeps,
                              sliceDeps,
                              plainDeps,
                              proxyMethodsCache,
                              importTracker,
                              publisherBindings);
        out.println("    }");
    }

    private void generateWrapperRecord(PrintWriter out, SliceModel model, ImportTracker importTracker) {
        var sliceName = model.simpleName();
        var wrapperName = sliceName + "Wrapper";
        // Generate record components - one Fn1 per method
        var components = new ArrayList<String>();

        for (var method : model.methods()) {
            var responseType = importTracker.use(method.responseType().toString());
            var effectiveParamType = effectiveParamTypeString(method, model, importTracker);

            components.add("Fn1<Promise<" + responseType + ">, " + effectiveParamType + "> " + method.name() + "Fn");
        }

        out.println("        record " + wrapperName
                   + "(" + String.join(",\n                                  ", components)
                   + ")");
        out.println("               implements " + sliceName + " {");
        // Generate method implementations
        //
        // These branch on the PAYLOAD view, and a context-carrying subscriber (#386 D5) never
        // reaches here: the processor refuses MessageContext combined with method interceptors, and
        // this record is only generated when the slice has interceptors. That refusal is load-bearing,
        // not incidental. Do not "fix" this branching to accept the 2-arg shape — every Fn1 component
        // above is typed on the payload alone, so the only way to make it compile is to drop the
        // context on the floor, which is precisely the lie D5 exists to prevent.
        for (var method : model.methods()) {
            var responseType = importTracker.use(method.responseType().toString());

            out.println();
            out.println("            @Override");
            if (method.hasNoParams()) {
                out.println("            public Promise<" + responseType + "> " + method.name() + "() {");
                out.println("                return " + method.name() + "Fn.apply(Unit.unit());");
            } else if (method.hasSingleParam()) {
                var paramType = importTracker.use(method.parameters().getFirst().type().toString());

                out.println("            public Promise<" + responseType
                           + "> " + method.name()
                           + "(" + paramType
                           + " " + method.parameters().getFirst().name()
                           + ") {");
                out.println("                return " + method.name()
                           + "Fn.apply(" + method.parameters().getFirst().name()
                           + ");");
            } else {
                var paramList = method.parameters()
                                      .stream()
                                      .map(p -> importTracker.use(p.type().toString()) + " " + p.name())
                                      .collect(Collectors.joining(", "));
                var requestRecordName = capitalize(method.name()) + "Request";
                var argList = method.parameters()
                                    .stream()
                                    .map(MethodParameterInfo::name)
                                    .collect(Collectors.joining(", "));

                out.println("            public Promise<" + responseType
                           + "> " + method.name()
                           + "(" + paramList
                           + ") {");
                out.println("                return " + method.name()
                           + "Fn.apply(new " + requestRecordName
                           + "(" + argList
                           + "));");
            }

            out.println("            }");
        }

        out.println("        }");
    }

    private record AllEntry(String varName, String promiseExpression) {}

    /// The implicit provision of a routed slice's JSON codec settings (#2378); `resources.toml` `[json]`, live.
    private static final String JSON_SETTINGS_PROVIDE = "ctx.resources().provide(JsonCodecSettings.class, \"json\")";

    private record PlainInterfaceFactoryParam(String varName, ResourceQualifierModel qualifier) {
        /// Returns the fully qualified resource type name for use in generated source code.
        String qualifiedResourceTypeName() {
            return qualifier.resourceType()
                            .toString();
        }
    }

    /// Analyze a plain interface's factory method for @ResourceQualifier-annotated parameters.
    private List<PlainInterfaceFactoryParam> analyzePlainInterfaceResourceParams(DependencyModel dep) {
        var typeElement = elements.getTypeElement(dep.interfaceQualifiedName());

        if (typeElement == null) {
            return List.of();
        }

        var factoryMethodName = lowercaseFirst(dep.interfaceSimpleName());

        for (var enclosed : typeElement.getEnclosedElements()) {
            if (enclosed.getKind() != ElementKind.METHOD) {
                continue;
            }

            var method = (ExecutableElement) enclosed;

            if (!method.getModifiers().contains(Modifier.STATIC) || !method.getSimpleName()
                                                                           .toString()
                                                                           .equals(factoryMethodName)) {
                continue;
            }

            var result = new ArrayList<PlainInterfaceFactoryParam>();

            for (var param : method.getParameters()) {
                ResourceQualifierModel.fromParameter(param, processingEnv).onPresent(qualifier -> result.add(new PlainInterfaceFactoryParam(dep.parameterName()
                                                                                                                                           + "_" + param.getSimpleName(),
                                                                                                                                            qualifier)));
            }

            return result;
        }

        return List.of();
    }

    /// Collect unique interceptor provisions across all methods, deduplicating by (type, config).
    ///
    /// The variable name derived from a qualifier is used verbatim as a lambda parameter in the
    /// generated factory, so the config section is sanitized into an identifier fragment first.
    /// Sanitization is lossy (`a-b` and `a_b` collapse), while deduplication still treats those
    /// as two distinct entries — hence issued names are tracked and de-collided with a numeric
    /// suffix. Both steps are required: without either, the generated source fails to compile.
    private List<InterceptorEntry> collectUniqueInterceptors(SliceModel model) {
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
    private static String provisionKey(ResourceQualifierModel interceptor, MethodModel method) {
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
    private String variableNameFor(ResourceQualifierModel interceptor, MethodModel method) {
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

    private record InterceptorEntry(String varName, ResourceQualifierModel qualifier, MethodModel firstMethod) {}

    private void generateCreationChain(PrintWriter out,
                                       SliceModel model,
                                       List<DependencyModel> resourceDeps,
                                       List<DependencyModel> sliceDeps,
                                       List<DependencyModel> plainDeps,
                                       Map<String, List<ProxyMethodInfo>> proxyMethodsCache,
                                       ImportTracker importTracker,
                                       Map<String, ResolvedTopicConstant> publisherBindings) {
        var sliceName = model.simpleName();
        var entries = new ArrayList<AllEntry>();
        // Resource deps
        for (var resource : resourceDeps) {
            entries.add(new AllEntry(resource.parameterName(),
                                     generateResourceProvideCall(resource, importTracker, publisherBindings)));
        }
        // Interceptor deps (deduplicated)
        var interceptorEntries = collectUniqueInterceptors(model);

        for (var ie : interceptorEntries) {
            entries.add(new AllEntry(ie.varName(), generateInterceptorProvideCall(ie, model, importTracker)));
        }
        // Slice method handles
        for (var dep : sliceDeps) {
            if (terraTarget()) {
                entries.add(new AllEntry(dep.parameterName(),
                                         "ctx.slice(" + importTracker.use(dep.interfaceQualifiedName()) + ".class)"));
                continue;
            }

            var methods = proxyMethodsCache.get(dep.interfaceQualifiedName());

            for (var method : methods) {
                var handle = new HandleInfo(dep, method);

                entries.add(new AllEntry(handle.varName(), generateMethodHandleCall(handle, importTracker)));
            }
        }
        // Analyze plain interface factory params and add resource provisions
        var plainInterfaceParams = new LinkedHashMap<String, List<PlainInterfaceFactoryParam>>();

        for (var dep : plainDeps) {
            var params = analyzePlainInterfaceResourceParams(dep);

            if (!params.isEmpty()) {
                plainInterfaceParams.put(dep.parameterName(), params);
                for (var param : params) {
                    entries.add(new AllEntry(param.varName(),
                                             "ctx.resources().provide(" + importTracker.use(param.qualifiedResourceTypeName())
                                            + ".class, \"" + escapeJavaString(param.qualifier().configSection())
                                            + "\")"));
                }
            }
        }

        if (entries.isEmpty()) {
            // No async deps — plain deps are constructed synchronously
            generateSyncOnlyBody(out, model, sliceName, plainDeps, plainInterfaceParams, importTracker);

            return;
        }

        var varNames = entries.stream().map(AllEntry::varName).toList();
        var isNonDirect = model.factoryReturnKind() != SliceModel.FactoryReturnKind.DIRECT;
        var chainMethod = isNonDirect
                          ? "flatMap"
                          : "map";

        if (entries.size() <= BatchedAll.MAX_FLAT_ARITY) {
            // Flat Promise.all(...) — unchanged for slices within the core arity-15 ceiling.
            out.println("        return Promise.all(");
            for (int i = 0; i < entries.size(); i++) {
                var entry = entries.get(i);
                var comma = (i < entries.size() - 1)
                            ? ","
                            : "";

                out.println("            " + entry.promiseExpression() + comma);
            }

            out.println("        )");
            out.println("        ." + chainMethod + "((" + String.join(", ", varNames) + ") -> {");
            generateCreationBody(out,
                                 model,
                                 sliceDeps,
                                 plainDeps,
                                 plainInterfaceParams,
                                 proxyMethodsCache,
                                 interceptorEntries,
                                 importTracker);
            out.println("        });");
        } else {
            // More than 15 asynchronously provisioned dependencies: batch them into <=15-wide Tuple
            // parts (materialized with .id()) that all launch before the outer join, then cascade
            // Tuple.map to rebind every value for the factory. This lifts the former hard limit while
            // preserving Promise.all's concurrency and collect-all-failures semantics.
            var partExprs = entries.stream().map(AllEntry::promiseExpression).toList();
            var openParens = BatchedAll.openBatchedPromiseBody(out, partExprs, varNames, chainMethod);

            generateCreationBody(out,
                                 model,
                                 sliceDeps,
                                 plainDeps,
                                 plainInterfaceParams,
                                 proxyMethodsCache,
                                 interceptorEntries,
                                 importTracker);
            BatchedAll.closeBatchedPromiseBody(out, openParens);
        }
    }

    /// Emits the creation-chain body — proxy-record instantiation, plain-interface construction and
    /// the factory call/wrap — that runs inside the innermost `Promise.all(...).<chain>((...) -> {`
    /// lambda. Shared by the flat and the batched (&gt;15 dependency) assembly shapes.
    private void generateCreationBody(PrintWriter out,
                                      SliceModel model,
                                      List<DependencyModel> sliceDeps,
                                      List<DependencyModel> plainDeps,
                                      Map<String, List<PlainInterfaceFactoryParam>> plainInterfaceParams,
                                      Map<String, List<ProxyMethodInfo>> proxyMethodsCache,
                                      List<InterceptorEntry> interceptorEntries,
                                      ImportTracker importTracker) {
        var sliceName = model.simpleName();
        var isNonDirect = model.factoryReturnKind() != SliceModel.FactoryReturnKind.DIRECT;
        // Terra injects the fully intercepted dependency once; Aether builds invocation proxies.
        for (var dep : terraTarget()
                       ? List.<DependencyModel> of()
                       : sliceDeps) {
            var methods = proxyMethodsCache.get(dep.interfaceQualifiedName());
            var handleArgs = methods.stream().map(m -> dep.parameterName() + "_" + m.name).toList();

            out.println("            var " + dep.parameterName()
                       + " = new " + dep.localRecordName()
                       + "(" + String.join(", ", handleArgs)
                       + ");");
        }
        // Construct plain interface deps
        for (var dep : plainDeps) {
            var factoryMethodName = lowercaseFirst(dep.interfaceSimpleName());
            var params = plainInterfaceParams.getOrDefault(dep.parameterName(), List.of());
            var argList = params.stream().map(PlainInterfaceFactoryParam::varName).collect(Collectors.joining(", "));
            var stepCall = dep.sourceUsableName() + "." + factoryMethodName + "(" + argList + ")";

            out.println("            var " + dep.parameterName()
                       + " = " + (terraTarget()
                                  ? "ctx.retainStep(\"" + dep.parameterName() + "\", " + stepCall + ")"
                                  : stepCall)
                       + ";");
        }
        // Call factory and wrap
        var factoryArgs = model.dependencies().stream().map(DependencyModel::parameterName).toList();
        var factoryCall = sliceName + "." + model.factoryMethodName() + "(" + String.join(", ", factoryArgs) + ")";

        if (isNonDirect) {
            generateNonDirectAsyncFactoryCall(out, model, factoryCall, interceptorEntries, importTracker);
        } else if (model.hasMethodInterceptors()) {
            out.println("            var impl = " + factoryCall + ";");
            out.println();
            generateInterceptorWrapping(out, model, interceptorEntries, "            ", importTracker);
        } else {
            out.println("            return " + factoryCall + ";");
        }
    }

    private void generateNonDirectAsyncFactoryCall(PrintWriter out,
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

    private void generateNoDepInterceptorBody(PrintWriter out,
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

    private void generateNonDirectNoDepInterceptorBody(PrintWriter out,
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

    /// Generates body when there are no async entries (only plain/no deps).
    private void generateSyncOnlyBody(PrintWriter out,
                                      SliceModel model,
                                      String sliceName,
                                      List<DependencyModel> plainDeps,
                                      Map<String, List<PlainInterfaceFactoryParam>> plainInterfaceParams,
                                      ImportTracker importTracker) {
        if (model.hasMethodInterceptors()) {
            generateNoDepInterceptorBody(out, model, sliceName, importTracker);

            return;
        }
        // Construct plain interface deps synchronously
        for (var dep : plainDeps) {
            var factoryMethodName = lowercaseFirst(dep.interfaceSimpleName());
            var params = plainInterfaceParams.getOrDefault(dep.parameterName(), List.of());
            var argList = params.stream().map(PlainInterfaceFactoryParam::varName).collect(Collectors.joining(", "));
            var stepCall = dep.sourceUsableName() + "." + factoryMethodName + "(" + argList + ")";

            out.println("        var " + dep.parameterName()
                       + " = " + (terraTarget()
                                  ? "ctx.retainStep(\"" + dep.parameterName() + "\", " + stepCall + ")"
                                  : stepCall)
                       + ";");
        }

        var factoryArgs = buildFactoryArgs(model, plainDeps);
        var factoryCall = sliceName + "." + model.factoryMethodName() + "(" + String.join(", ", factoryArgs) + ")";

        switch (model.factoryReturnKind()) {
            case DIRECT -> {
                out.println("        var instance = " + factoryCall + ";");
                out.println("        return Promise.success(instance);");
            }
            case RESULT -> out.println("        return " + factoryCall + ".async();");
            case OPTION -> out.println("        return " + factoryCall + ".toResult().async();");
            case PROMISE -> out.println("        return " + factoryCall + ";");
        }
    }

    /// Generate interceptor wrapping for each method.
    /// Interceptors compose inside-out: last annotation = innermost, first = outermost.
    private void generateInterceptorWrapping(PrintWriter out,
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
    private String generateInterceptorProvideCall(InterceptorEntry entry,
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

    private String generateProvideWithContext(String configSection,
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
    private Option<KeyExtractorInfo> findKeyInfoForInterceptor(InterceptorEntry entry) {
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

    private List<String> buildFactoryArgs(SliceModel model, List<DependencyModel> plainDeps) {
        return model.dependencies()
                    .stream()
                    .map(DependencyModel::parameterName)
                    .toList();
    }

    private record HandleInfo(DependencyModel dep, ProxyMethodInfo method) {
        String varName() {
            return dep.parameterName() + "_" + method.name;
        }
    }

    private String generateMethodHandleCall(HandleInfo handle, ImportTracker importTracker) {
        var artifact = escapeJavaString(handle.dep.fullArtifact().or(() -> "UNRESOLVED"));
        var methodName = escapeJavaString(handle.method.name);
        var requestType = resolveProxyRequestType(handle, importTracker);
        var responseType = importTracker.use(handle.method.responseType);

        return "ctx.invoker().methodHandle(\"" + artifact
             + "\", \"" + methodName
             + "\",\n"
             + "                                                     new TypeToken<" + requestType
             + ">() {},\n"
             + "                                                     new TypeToken<" + responseType
             + ">() {}).async()";
    }

    private String resolveProxyRequestType(HandleInfo handle, ImportTracker importTracker) {
        if (handle.method.takesCaller()) {
            return importTracker.use(CALLER_REQUEST_TYPE);
        }

        if (handle.method.hasNoParams()) {
            return "Unit";
        }

        if (handle.method.hasSingleParam()) {
            return importTracker.use(handle.method.params.getFirst().type());
        }

        return handle.method.requestRecordName();
    }

    private record ProxyParamInfo(String name, String type) {}

    /// `requestRecordName` names the factory-level record a multi-parameter payload is encoded as; `receiverRecordName`
    /// is the fully-qualified name of the record the callee's factory decodes it as, whose tag that record's codec
    /// writes.
    private record ProxyMethodInfo(String name,
                                   String responseType,
                                   List<ProxyParamInfo> params,
                                   String requestRecordName,
                                   String receiverRecordName) {
        /// #2157: the callee takes a `SecurityContext`, so the call carries its caller's identity beside the payload.
        boolean takesCaller() {
            return takesCaller(params);
        }

        static boolean takesCaller(List<ProxyParamInfo> params) {
            return params.stream()
                         .anyMatch(p -> p.type()
                                         .equals(MethodModel.SECURITY_CONTEXT_TYPE));
        }

        /// The parameters encoded as the payload: all but the security ones of a [#takesCaller] call.
        List<ProxyParamInfo> wireParams() {
            return takesCaller()
                   ? params.stream()
                           .filter(p -> !isSecurityType(p.type()))
                           .toList()
                   : params;
        }

        /// The payload is a record: two or more parameters remain on the wire.
        boolean hasPayloadRecord() {
            return wireParams().size() > 1;
        }

        private static boolean isSecurityType(String type) {
            return type.equals(MethodModel.SECURITY_CONTEXT_TYPE) || type.equals(MethodModel.PRINCIPAL_TYPE);
        }

        boolean hasNoParams() {
            return params.isEmpty();
        }

        boolean hasSingleParam() {
            return params.size() == 1;
        }

        boolean hasMultipleParams() {
            return params.size() > 1;
        }

        String effectiveRequestType() {
            if (hasNoParams()) {
                return "Unit";
            }

            if (hasSingleParam()) {
                return params.getFirst()
                             .type();
            }
            // For multi-param, the request record is not used for proxy — the dep interface defines
            // the method, so we use the dep's generated record name which is resolved by the caller
            throw new IllegalStateException("effectiveRequestType called on multi-param proxy method");
        }
    }

    /// #663: dependency methods follow Java interface-inheritance semantics — the scan walks
    /// the super-interface closure breadth-first from the dependency interface, so inherited
    /// abstract methods are proxied (or rejected by the #612 gate) exactly like declared ones.
    /// Before the walk they silently vanished from the scan and javac then failed on the
    /// generated proxy record ("does not override abstract method"), anchored in code the
    /// user never wrote. BFS keeps generation deterministic: declared methods first in
    /// declaration order, then supers level by level in declaration order. The signature set
    /// makes the nearest declaration win an override chain (one proxy entry per signature);
    /// signatures and generated types use `asMemberOf` so a generic super's `lookup(K)` seen
    /// through `extends KeyedQuery<String>` is `lookup(String)`, and its override collapses
    /// onto it.
    private List<ProxyMethodInfo> collectProxyMethods(DependencyModel dep) {
        var methods = new ArrayList<ProxyMethodInfo>();
        var interfaceElement = elements.getTypeElement(dep.interfaceQualifiedName());

        if (interfaceElement == null || !(dep.interfaceType() instanceof DeclaredType dependencyType)) {
            return methods;
        }

        var seenSignatures = new HashSet<String>();
        var visited = new HashSet<String>();
        var queue = new ArrayDeque<TypeElement>();

        queue.add(interfaceElement);
        visited.add(interfaceElement.getQualifiedName().toString());
        while (!queue.isEmpty()) {
            var iface = queue.removeFirst();

            for (var enclosed : iface.getEnclosedElements()) {
                if (enclosed.getKind() != ElementKind.METHOD) {
                    continue;
                }

                var method = (ExecutableElement) enclosed;
                // Only ABSTRACT methods are proxy candidates. javax.lang.model reports implicit
                // modifiers, so this one check excludes static, default, AND Java 9+ private
                // interface methods — a modifier-skip list missed private and changed generated
                // output for interfaces that compiled before the super-interface walk.
                if (!method.getModifiers().contains(Modifier.ABSTRACT) || isObjectLevelMethod(method)) {
                    continue;
                }

                var resolved = (ExecutableType) types.asMemberOf(dependencyType, method);

                if (!seenSignatures.add(methodSignature(method, resolved))) {
                    continue;
                }
                // A dependency method taking a MessageContext cannot be proxied: the caller has no
                // envelope to draw one from. Left unchecked this generates silently — a phantom
                // request record pairing the event with a context nobody can supply.
                if (takesMessageContext(resolved)) {
                    reportContextTakingDependencyMethod(dep, method);
                    continue;
                }

                extractPromiseTypeArg(resolved.getReturnType()).map(responseType -> toProxyMethodInfo(dep,
                                                                                                      method,
                                                                                                      resolved,
                                                                                                      responseType))
                                     .onPresent(methods::add)
                                     .onEmpty(() -> reportNonPromiseDependencyMethod(dep, method, resolved));
            }

            for (var superType : iface.getInterfaces()) {
                if (superType instanceof DeclaredType dt && dt.asElement() instanceof TypeElement superInterface && visited.add(superInterface.getQualifiedName()
                                                                                                                                              .toString())) {
                    queue.addLast(superInterface);
                }
            }
        }

        return methods;
    }

    /// Override-chain identity: name + erased parameter types, both taken AFTER `asMemberOf`
    /// substitution so `put(T)` on a generic super and its override `put(String)` share one
    /// signature.
    private String methodSignature(ExecutableElement method, ExecutableType resolved) {
        var params = resolved.getParameterTypes()
                             .stream()
                             .map(t -> types.erasure(t)
                                            .toString())
                             .collect(Collectors.joining(","));

        return method.getSimpleName() + "(" + params + ")";
    }

    /// JLS 9.2: every interface implicitly declares abstract methods matching
    /// java.lang.Object's public methods; an explicit re-declaration (`String toString();`)
    /// is legal Java and is always satisfied by the generated record itself, so it is never
    /// a proxy candidate and never a #612 violation.
    private boolean isObjectLevelMethod(ExecutableElement method) {
        var name = method.getSimpleName().toString();
        var params = method.getParameters();

        if (params.isEmpty()) {
            return name.equals("toString") || name.equals("hashCode");
        }

        return params.size() == 1
               && name.equals("equals")
               && isJavaLangObject(params.getFirst().asType());
    }

    /// Type identity, not string spelling: a TYPE_USE annotation (`equals(@Nullable Object)`)
    /// rides along in `TypeMirror#toString`, so string comparison misclassifies the
    /// re-declaration. Erasure + `isSameType` keys on the type itself.
    private boolean isJavaLangObject(TypeMirror type) {
        var objectType = elements.getTypeElement("java.lang.Object").asType();

        return types.isSameType(types.erasure(type), objectType);
    }

    private ProxyMethodInfo toProxyMethodInfo(DependencyModel dep,
                                              ExecutableElement method,
                                              ExecutableType resolved,
                                              String responseType) {
        var names = method.getParameters();
        var resolvedTypes = resolved.getParameterTypes();
        var params = new ArrayList<ProxyParamInfo>(names.size());

        for (int i = 0; i < names.size(); i++) {
            params.add(new ProxyParamInfo(names.get(i).getSimpleName().toString(),
                                          resolvedTypes.get(i).toString()));
        }

        var name = method.getSimpleName().toString();

        return new ProxyMethodInfo(name,
                                   responseType,
                                   List.copyOf(params),
                                   dep.parameterName() + "_" + capitalize(name) + "Request",
                                   receiverRecordName(dep, name, ProxyMethodInfo.takesCaller(params)));
    }

    /// The record the callee's factory (`<interface>Factory`, as for every slice) decodes a multi-parameter payload as:
    /// its wire record for a caller-taking method (#2157), its request record otherwise.
    private String receiverRecordName(DependencyModel dep, String methodName, boolean takesCaller) {
        return dep.interfaceQualifiedName()
             + "Factory." + capitalize(methodName) + (takesCaller
                                                      ? "WireRequest"
                                                      : "Request");
    }

    private void generateLocalProxyRecord(PrintWriter out,
                                          DependencyModel dep,
                                          Map<String, List<ProxyMethodInfo>> proxyMethodsCache,
                                          ImportTracker importTracker) {
        var recordName = dep.localRecordName();
        var interfaceName = dep.interfaceLocalName();
        var methods = proxyMethodsCache.get(dep.interfaceQualifiedName());
        // Generate record with MethodHandle components (multi-param payload records are factory-level, see
        // generateProxyRequestRecords)
        var components = new ArrayList<String>();

        for (var m : methods) {
            var respType = importTracker.use(m.responseType);

            if (m.takesCaller()) {
                components.add("MethodHandle<" + respType
                              + ", " + importTracker.use(CALLER_REQUEST_TYPE)
                              + "> " + m.name
                              + "Handle");
            } else if (m.hasNoParams()) {
                components.add("MethodHandle<" + respType + ", Unit> " + m.name + "Handle");
            } else if (m.hasSingleParam()) {
                components.add("MethodHandle<" + respType
                              + ", " + importTracker.use(m.params.getFirst().type())
                              + "> " + m.name
                              + "Handle");
            } else {
                components.add("MethodHandle<" + respType + ", " + m.requestRecordName() + "> " + m.name + "Handle");
            }
        }

        out.println("        record " + recordName
                   + "(" + String.join(", ", components)
                   + ") implements " + interfaceName
                   + " {");
        // Generate method implementations
        for (var method : methods) {
            generateProxyMethod(out, method, importTracker);
        }

        out.println("        }");
    }

    private void generateProxyMethod(PrintWriter out, ProxyMethodInfo method, ImportTracker importTracker) {
        var respType = importTracker.use(method.responseType);

        out.println();
        out.println("            @Override");
        if (method.takesCaller()) {
            generateCallerProxyMethod(out, method, importTracker, respType);
        } else if (method.hasNoParams()) {
            out.println("            public Promise<" + respType + "> " + method.name + "() {");
            out.println("                return " + method.name + "Handle.invoke(Unit.unit());");
        } else if (method.hasSingleParam()) {
            out.println("            public Promise<" + respType
                       + "> " + method.name
                       + "(" + importTracker.use(method.params.getFirst().type())
                       + " " + method.params.getFirst().name()
                       + ") {");
            out.println("                return " + method.name
                       + "Handle.invoke(" + callArgument(method.params.getFirst(), importTracker)
                       + ");");
        } else {
            var paramList = method.params.stream()
                                         .map(p -> importTracker.use(p.type()) + " " + p.name())
                                         .collect(Collectors.joining(", "));
            var argList = method.params.stream()
                                       .map(p -> callArgument(p, importTracker))
                                       .collect(Collectors.joining(", "));

            out.println("            public Promise<" + respType + "> " + method.name + "(" + paramList + ") {");
            out.println("                return " + method.name
                       + "Handle.invoke(new " + method.requestRecordName()
                       + "(" + argList
                       + "));");
        }

        out.println("            }");
    }

    /// #2157: a call whose callee takes a `SecurityContext` hands its handle a [CallerRequest]: the payload (the wire
    /// parameters: none, one, or their request record) and the caller's identity, taken from the `SecurityContext`
    /// argument exactly as the caller holds it (none when it is unauthenticated or absent).
    private void generateCallerProxyMethod(PrintWriter out,
                                           ProxyMethodInfo method,
                                           ImportTracker importTracker,
                                           String respType) {
        var paramList = method.params.stream()
                                     .map(p -> importTracker.use(p.type()) + " " + p.name())
                                     .collect(Collectors.joining(", "));
        // takesCaller() guarantees the parameter; were it absent, `callerIdentity(null)` is "no identity", never a grant.
        var contextParam = method.params.stream()
                                        .filter(p -> p.type()
                                                      .equals(MethodModel.SECURITY_CONTEXT_TYPE))
                                        .map(ProxyParamInfo::name)
                                        .findFirst()
                                        .orElse("null");
        var identity = importTracker.use(MethodModel.SECURITY_CONTEXT_TYPE) + ".callerIdentity(" + contextParam + ")";

        out.println("            public Promise<" + respType + "> " + method.name + "(" + paramList + ") {");
        out.println("                return " + method.name
                   + "Handle.invoke(" + importTracker.use(CALLER_REQUEST_TYPE)
                   + ".callerRequest(" + callerPayload(method, importTracker)
                   + ", " + identity
                   + "));");
    }

    private String callerPayload(ProxyMethodInfo method, ImportTracker importTracker) {
        var wire = method.wireParams();

        if (wire.isEmpty()) {
            return "Unit.unit()";
        }

        if (wire.size() == 1) {
            return callArgument(wire.getFirst(), importTracker);
        }

        var argList = wire.stream().map(p -> callArgument(p, importTracker)).collect(Collectors.joining(", "));
        // `new` is deliberate (owner ruling on #3019, 2026-11-10): the record is processor-synthesised and only wraps the call's parameters as they are, so it cannot fail.
        return "new " + method.requestRecordName() + "(" + argList + ")";
    }

    /// The argument expression of an inter-slice call. A `RequestHeaders` argument that the caller passes as null is
    /// sent as empty headers instead of failing in the wire layer: absent headers and no headers are the same fact
    /// (#2879). Every other argument is passed through unchanged.
    private static String callArgument(ProxyParamInfo param, ImportTracker importTracker) {
        return param.type()
                    .equals(MethodModel.REQUEST_HEADERS_TYPE)
               ? nullAsEmptyHeaders(param.name(),
                                    importTracker.use(param.type()))
               : param.name();
    }

    private static String nullAsEmptyHeaders(String name, String headersType) {
        return "(" + name + " == null ? " + headersType + ".empty() : " + name + ")";
    }

    private void generateCreateSliceMethod(PrintWriter out,
                                           SliceModel model,
                                           Map<String, List<ProxyMethodInfo>> proxyMethodsCache,
                                           ImportTracker importTracker,
                                           boolean jsonSettings) {
        var sliceName = model.simpleName();
        var methodName = lowercaseFirst(sliceName);
        var sliceRecordName = methodName + "Slice";
        var sliceArtifactCoordinate = computeSliceArtifactCoordinate(sliceName);
        var hasTransitive = model.hasTransitiveAnnotatedMethods();
        // Collect plain interfaces with annotated methods for step field generation
        var transitiveSteps = hasTransitive
                              ? model.plainInterfaceModels()
                                     .stream()
                                     .filter(PlainInterfaceModel::hasAnnotatedMethods)
                                     .toList()
                              : List.<PlainInterfaceModel> of();

        out.println("    public static Promise<Slice> " + methodName + "Slice(SliceCreationContext ctx) {");
        // Generate local adapter record — add step fields when transitive methods exist
        var recordComponents = sliceName
                             + " delegate, ResourceProviderFacade resources" + (jsonSettings
                                                                                ? ", JsonCodecSettings jsonCodecSettings"
                                                                                : "");

        for (var step : transitiveSteps) {
            var stepDep = findDependencyByParamName(model, step.parameterName());

            if (stepDep != null) {
                var stepType = importTracker.use(stepDep.interfaceQualifiedName());

                recordComponents += ", " + stepType + " " + step.parameterName();
            }
        }

        out.println("        record " + sliceRecordName
                   + "(" + recordComponents
                   + ") implements Slice, " + sliceName
                   + " {");
        out.println("            @Override");
        out.println("            public List<SliceMethod<?, ?>> methods() {");
        out.println("                return List.of(");
        // Generate SliceMethod entries for each direct method
        var methods = model.methods();
        var totalEntries = methods.size() + countTransitiveMethods(transitiveSteps);
        var entryIndex = 0;

        for (int i = 0; i < methods.size(); i++) {
            var method = methods.get(i);

            entryIndex++;
            var comma = (entryIndex < totalEntries)
                        ? ","
                        : "";

            generateSliceMethodEntry(out, method, "delegate", null, importTracker);
            out.println("                    )" + comma);
        }
        // Generate SliceMethod entries for transitive methods
        for (var step : transitiveSteps) {
            for (var method : step.annotatedMethods()) {
                entryIndex++;
                var comma = (entryIndex < totalEntries)
                            ? ","
                            : "";

                generateSliceMethodEntry(out, method, step.parameterName(), step.parameterName(), importTracker);
                out.println("                    )" + comma);
            }
        }

        out.println("                );");
        out.println("            }");
        // Generate stop() override for resource cleanup
        out.println();
        out.println("            @Override");
        out.println("            public Promise<Unit> stop() {");
        out.println("                return resources.releaseAll(\"" + escapeJavaString(sliceArtifactCoordinate)
                   + "\");");
        out.println("            }");
        // Generate codec() override
        generateCodecOverride(out, model, proxyMethodsCache, importTracker);
        if (jsonSettings) {
            out.println();
            out.println("            @Override");
            out.println("            public JsonCodecSettings jsonCodecSettings() {");
            out.println("                return jsonCodecSettings;");
            out.println("            }");
        }
        // Generate delegate methods for the slice interface
        for (var method : methods) {
            out.println();
            out.println("            @Override");
            var responseType = importTracker.use(method.responseType().toString());
            // These overrides mirror the interface signature, so they branch on the DECLARED
            // parameters rather than the payload view: a context-carrying subscriber declares two
            // parameters and must be overridden with both, or the record fails to implement it.
            var declared = method.parameters();

            if (declared.isEmpty()) {
                out.println("            public Promise<" + responseType + "> " + method.name() + "() {");
                out.println("                return delegate." + method.name() + "();");
            } else if (declared.size() == 1) {
                var paramType = importTracker.use(declared.getFirst().type().toString());

                out.println("            public Promise<" + responseType
                           + "> " + method.name()
                           + "(" + paramType
                           + " " + declared.getFirst().name()
                           + ") {");
                out.println("                return delegate." + method.name() + "(" + declared.getFirst().name() + ");");
            } else {
                var paramList = declared.stream()
                                        .map(p -> importTracker.use(p.type().toString()) + " " + p.name())
                                        .collect(Collectors.joining(", "));
                var argList = declared.stream().map(MethodParameterInfo::name).collect(Collectors.joining(", "));

                out.println("            public Promise<" + responseType
                           + "> " + method.name()
                           + "(" + paramList
                           + ") {");
                out.println("                return delegate." + method.name() + "(" + argList + ");");
            }

            out.println("            }");
        }

        out.println("        }");
        out.println();
        out.println("        var resources = ctx.resources();");
        if (hasTransitive) {
            // Construct plain interface steps independently for transitive method exposure.
            // Steps with resource params need those resources provisioned first.
            var stepResourceEntries = new ArrayList<AllEntry>();
            var stepResourceParams = new LinkedHashMap<String, List<PlainInterfaceFactoryParam>>();

            for (var step : transitiveSteps) {
                var stepDep = findDependencyByParamName(model, step.parameterName());

                if (stepDep != null) {
                    var params = analyzePlainInterfaceResourceParams(stepDep);

                    if (!params.isEmpty()) {
                        stepResourceParams.put(step.parameterName(), params);
                        for (var param : params) {
                            stepResourceEntries.add(new AllEntry(param.varName(),
                                                                 "ctx.resources().provide(" + importTracker.use(param.qualifiedResourceTypeName())
                                                                + ".class, \"" + escapeJavaString(param.qualifier()
                                                                                                       .configSection())
                                                                + "\")"));
                        }
                    }
                }
            }
            // The JSON codec settings are one more value provisioned in parallel with create().
            if (jsonSettings) {
                stepResourceEntries.add(new AllEntry("jsonCodecSettings", JSON_SETTINGS_PROVIDE));
            }

            if (stepResourceEntries.isEmpty()) {
                // No async provisioning needed for steps — construct them synchronously in map closure
                generateTransitiveMapClosure(out,
                                             model,
                                             methodName,
                                             sliceRecordName,
                                             transitiveSteps,
                                             stepResourceParams,
                                             importTracker);
            } else {
                // Need to provision step resources in parallel with create()
                generateTransitiveWithResources(out,
                                                model,
                                                methodName,
                                                sliceRecordName,
                                                transitiveSteps,
                                                stepResourceEntries,
                                                stepResourceParams,
                                                importTracker,
                                                jsonSettings);
            }
        } else if (jsonSettings) {
            out.println("        return Promise.all(" + methodName + "(ctx), " + JSON_SETTINGS_PROVIDE + ")");
            out.println("                      .map((impl, jsonCodecSettings) -> new " + sliceRecordName
                       + "(impl, resources, jsonCodecSettings));");
        } else {
            out.println("        return " + methodName + "(ctx)");
            out.println("                   .map(impl -> new " + sliceRecordName + "(impl, resources));");
        }

        out.println("    }");
    }

    private void generateTransitiveMapClosure(PrintWriter out,
                                              SliceModel model,
                                              String methodName,
                                              String sliceRecordName,
                                              List<PlainInterfaceModel> transitiveSteps,
                                              Map<String, List<PlainInterfaceFactoryParam>> stepResourceParams,
                                              ImportTracker importTracker) {
        out.println("        return " + methodName + "(ctx)");
        out.println("                   .map(impl -> {");
        for (var step : transitiveSteps) {
            var stepDep = findDependencyByParamName(model, step.parameterName());

            if (stepDep != null) {
                var factoryMethodName = lowercaseFirst(stepDep.interfaceSimpleName());
                var params = stepResourceParams.getOrDefault(step.parameterName(), List.of());
                var argList = params.stream()
                                    .map(PlainInterfaceFactoryParam::varName)
                                    .collect(Collectors.joining(", "));

                out.println("                       var " + step.parameterName()
                           + " = " + importTracker.use(stepDep.interfaceQualifiedName())
                           + "." + factoryMethodName
                           + "(" + argList
                           + ");");
            }
        }

        var ctorArgs = "impl, resources";

        for (var step : transitiveSteps) {
            ctorArgs += ", " + step.parameterName();
        }

        out.println("                       return new " + sliceRecordName + "(" + ctorArgs + ");");
        out.println("                   });");
    }

    private void generateTransitiveWithResources(PrintWriter out,
                                                 SliceModel model,
                                                 String methodName,
                                                 String sliceRecordName,
                                                 List<PlainInterfaceModel> transitiveSteps,
                                                 List<AllEntry> stepResourceEntries,
                                                 Map<String, List<PlainInterfaceFactoryParam>> stepResourceParams,
                                                 ImportTracker importTracker,
                                                 boolean jsonSettings) {
        // Use Promise.all to provision step resources in parallel with create()
        var leafExprs = new ArrayList<String>();

        leafExprs.add(methodName + "(ctx)");
        stepResourceEntries.forEach(e -> leafExprs.add(e.promiseExpression()));
        var varNames = new ArrayList<String>();

        varNames.add("impl");
        stepResourceEntries.forEach(e -> varNames.add(e.varName()));
        if (leafExprs.size() <= BatchedAll.MAX_FLAT_ARITY) {
            out.println("        return Promise.all(");
            for (int i = 0; i < leafExprs.size(); i++) {
                var comma = (i < leafExprs.size() - 1)
                            ? ","
                            : "";

                out.println("            " + leafExprs.get(i) + comma);
            }

            out.println("        )");
            out.println("        .map((" + String.join(", ", varNames) + ") -> {");
            generateTransitiveResourceBody(out,
                                           model,
                                           sliceRecordName,
                                           transitiveSteps,
                                           stepResourceParams,
                                           importTracker,
                                           jsonSettings);
            out.println("        });");
        } else {
            // More than 15 provisioned values (create() + step resources): batch to stay within the
            // core Promise.all ceiling while keeping the parallel provisioning semantics.
            var openParens = BatchedAll.openBatchedPromiseBody(out, leafExprs, varNames, "map");

            generateTransitiveResourceBody(out,
                                           model,
                                           sliceRecordName,
                                           transitiveSteps,
                                           stepResourceParams,
                                           importTracker,
                                           jsonSettings);
            BatchedAll.closeBatchedPromiseBody(out, openParens);
        }
    }

    private void generateTransitiveResourceBody(PrintWriter out,
                                                SliceModel model,
                                                String sliceRecordName,
                                                List<PlainInterfaceModel> transitiveSteps,
                                                Map<String, List<PlainInterfaceFactoryParam>> stepResourceParams,
                                                ImportTracker importTracker,
                                                boolean jsonSettings) {
        for (var step : transitiveSteps) {
            var stepDep = findDependencyByParamName(model, step.parameterName());

            if (stepDep != null) {
                var factoryMethodName = lowercaseFirst(stepDep.interfaceSimpleName());
                var params = stepResourceParams.getOrDefault(step.parameterName(), List.of());
                var argList = params.stream()
                                    .map(PlainInterfaceFactoryParam::varName)
                                    .collect(Collectors.joining(", "));

                out.println("            var " + step.parameterName()
                           + " = " + importTracker.use(stepDep.interfaceQualifiedName())
                           + "." + factoryMethodName
                           + "(" + argList
                           + ");");
            }
        }

        var ctorArgs = jsonSettings
                       ? "impl, resources, jsonCodecSettings"
                       : "impl, resources";

        for (var step : transitiveSteps) {
            ctorArgs += ", " + step.parameterName();
        }

        out.println("            return new " + sliceRecordName + "(" + ctorArgs + ");");
    }

    /// Generate a single SliceMethod entry for the methods() list.
    /// When stepPrefix is non-null, the method name is qualified with the step parameter name.
    private void generateSliceMethodEntry(PrintWriter out,
                                          MethodModel method,
                                          String delegateExpr,
                                          String stepPrefix,
                                          ImportTracker importTracker) {
        var qualifiedName = (stepPrefix != null)
                            ? stepPrefix + capitalize(method.name())
                            : method.name();
        var escapedMethodName = escapeJavaString(qualifiedName);
        var responseType = importTracker.use(method.responseType().toString());

        out.println("                    new SliceMethod<>(");
        out.println("                        MethodName.methodName(\"" + escapedMethodName
                   + "\").expect(\"method name literal: " + escapedMethodName
                   + "\"),");
        if (method.hasMessageContext()) {
            // #386 D5: the dispatcher delivers a ContextualEvent; the adapter unpacks it so the user
            // method keeps its declared (T event, MessageContext context) shape.
            var contextualEvent = importTracker.use(CONTEXTUAL_EVENT_TYPE);
            var eventType = importTracker.use(method.payloadParameters().getFirst().type().toString());

            out.println("                        contextual -> " + delegateExpr
                       + "." + method.name()
                       + "((" + eventType
                       + ") contextual.event(), contextual.context()),");
            out.println("                        new TypeToken<" + responseType + ">() {},");
            out.println("                        new TypeToken<" + contextualEvent + ">() {}");
        } else if (method.takesCaller()) {
            // #2157: the bridge delivers a CallerRequest (the decoded payload and the caller's identity); the adapter
            // hands the identity to the security parameters, so the user method keeps its declared shape.
            var callerRequest = importTracker.use(CALLER_REQUEST_TYPE);
            var argList = method.parameters()
                                .stream()
                                .map(p -> callerArgument(method, p, importTracker))
                                .collect(Collectors.joining(", "));

            out.println("                        __caller -> " + delegateExpr
                       + "." + method.name()
                       + "(" + argList
                       + "),");
            out.println("                        new TypeToken<" + responseType + ">() {},");
            out.println("                        new TypeToken<" + callerRequest + ">() {}");
        } else if (method.hasNoParams()) {
            out.println("                        _unit -> " + delegateExpr + "." + method.name() + "(),");
            out.println("                        new TypeToken<" + responseType + ">() {},");
            out.println("                        new TypeToken<Unit>() {}");
        } else if (method.hasSingleParam()) {
            out.println("                        " + delegateExpr + "::" + method.name() + ",");
            out.println("                        new TypeToken<" + responseType + ">() {},");
            out.println("                        new TypeToken<" + importTracker.use(method.parameters()
                                                                                           .getFirst()
                                                                                           .type()
                                                                                           .toString())
                       + ">() {}");
        } else {
            var requestRecordName = capitalize(method.name()) + "Request";
            var argList = method.parameters()
                                .stream()
                                .map(p -> "request." + p.name() + "()")
                                .collect(Collectors.joining(", "));

            out.println("                        request -> " + delegateExpr
                       + "." + method.name()
                       + "(" + argList
                       + "),");
            out.println("                        new TypeToken<" + responseType + ">() {},");
            out.println("                        new TypeToken<" + requestRecordName + ">() {}");
        }
    }

    private int countTransitiveMethods(List<PlainInterfaceModel> transitiveSteps) {
        return transitiveSteps.stream()
                              .mapToInt(step -> step.annotatedMethods()
                                                    .size())
                              .sum();
    }

    private DependencyModel findDependencyByParamName(SliceModel model, String parameterName) {
        return model.dependencies()
                    .stream()
                    .filter(dep -> dep.parameterName()
                                      .equals(parameterName))
                    .findFirst()
                    .orElse(null);
    }

    /// The argument a caller-taking method (#2157) is given for `param`: the caller's context for a `SecurityContext`,
    /// its principal for a `Principal`, and the payload (or its record component) for every other parameter.
    private String callerArgument(MethodModel method, MethodParameterInfo param, ImportTracker importTracker) {
        if (MethodModel.isSecurityContextParam(param)) {
            return importTracker.use(MethodModel.SECURITY_CONTEXT_TYPE) + ".securityContext(__caller.caller())";
        }

        if (MethodModel.isPrincipalParam(param)) {
            return importTracker.use(MethodModel.SECURITY_CONTEXT_TYPE)
                 + ".securityContext(__caller.caller()).principal()";
        }

        return hasWireRequestRecord(method)
               ? "((" + wireRequestRecordName(method) + ") __caller.request())." + param.name() + "()"
               : "((" + importTracker.use(param.type().toString()) + ") __caller.request())";
    }

    /// Returns the effective parameter type string for a method.
    /// 0-param -> "Unit", 1-param -> the param type, N-param -> generated request record name.
    private String effectiveParamTypeString(MethodModel method, SliceModel model, ImportTracker importTracker) {
        if (method.hasNoParams()) {
            return "Unit";
        }

        if (method.hasSingleParam()) {
            return importTracker.use(method.parameters().getFirst().type().toString());
        }

        return capitalize(method.name()) + "Request";
    }

    private static final String PROMISE_QUALIFIED_NAME = "org.pragmatica.lang.Promise";

    /// The erasure check is load-bearing (#612): without it, ANY generic return type yielded its
    /// first type argument, so `Result<T>` and `Option<T>` were silently treated as `Promise<T>`
    /// and generated a wrong-shaped proxy method, while non-generic returns vanished without a
    /// diagnostic. Now only a genuine Promise extracts; everything else reports (see
    /// [#reportNonPromiseDependencyMethod]).
    private Option<String> extractPromiseTypeArg(TypeMirror type) {
        if (type instanceof DeclaredType dt && dt.asElement() instanceof TypeElement typeElement && typeElement.getQualifiedName()
                                                                                                               .contentEquals(PROMISE_QUALIFIED_NAME)) {
            var typeArgs = dt.getTypeArguments();

            if (!typeArgs.isEmpty()) {
                return Option.some(typeArgs.getFirst().toString());
            }
        }

        return Option.none();
    }

    /// True when a dependency method's last parameter is the delivery context (#386 D5). Matched on
    /// the resolved parameter types so a generic super-interface substitution is seen correctly.
    private boolean takesMessageContext(ExecutableType resolved) {
        var params = resolved.getParameterTypes();

        return ! params.isEmpty() && MethodModel.MESSAGE_CONTEXT_TYPE.equals(types.erasure(params.getLast()).toString());
    }

    private void reportContextTakingDependencyMethod(DependencyModel dep, ExecutableElement method) {
        var declaringInterface = ((TypeElement) method.getEnclosingElement()).getQualifiedName().toString();

        processingEnv.getMessager()
                     .printMessage(Diagnostic.Kind.ERROR,
                                   MessageContextRule.dependencyMethodViolation(declaringInterface,
                                                                                method.getSimpleName().toString(),
                                                                                dep.interfaceQualifiedName()),
                                   method);
    }

    /// #612: silence was the failure mode — a non-Promise method vanished from the generated
    /// proxy (or, worse, a generic non-Promise one was misread as a Promise) and the caller found
    /// out at runtime. Same policy as codec tag collisions and unregistered resources: refuse
    /// loudly at compile time, anchored on the offending method element. #663 extends the gate to
    /// inherited methods: the message names the declaring interface (where the signature lives)
    /// and, when that differs from the dependency the slice factory takes, the inheriting
    /// dependency; the return type is reported after `asMemberOf` substitution.
    private void reportNonPromiseDependencyMethod(DependencyModel dep,
                                                  ExecutableElement method,
                                                  ExecutableType resolved) {
        var declaringInterface = ((TypeElement) method.getEnclosingElement()).getQualifiedName().toString();
        var inheritedNote = declaringInterface.equals(dep.interfaceQualifiedName())
                            ? ""
                            : " (inherited by dependency %s)".formatted(dep.interfaceQualifiedName());

        processingEnv.getMessager()
                     .printMessage(Diagnostic.Kind.ERROR,
                                   "Slice dependency method %s.%s returns %s; a slice dependency method must return Promise<T> — slice-to-slice calls are remote-capable, and local shapes (Result, Option, bare values) belong on a step or leaf%s".formatted(declaringInterface,
                                                                                                                                                                                                                                                               method.getSimpleName(),
                                                                                                                                                                                                                                                               resolved.getReturnType(),
                                                                                                                                                                                                                                                               inheritedNote),
                                   method);
    }

    /// Escapes a string for safe embedding in Java string literals.
    private String escapeJavaString(String input) {
        if (input == null) {
            return "";
        }

        var sb = new StringBuilder(input.length());

        for (int i = 0; i < input.length(); i++) {
            char c = input.charAt(i);

            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> sb.append(c);
            }
        }

        return sb.toString();
    }

    /// Converts first letter to lowercase following JBCT naming conventions.
    static String lowercaseFirst(String name) {
        if (name == null || name.isEmpty()) {
            return "";
        }

        int i = 0;

        while (i < name.length() && Character.isUpperCase(name.charAt(i))) {
            i++;
        }

        if (i == 0) {
            return name;
        }

        if (i == 1) {
            return Character.toLowerCase(name.charAt(0)) + name.substring(1);
        }

        if (i < name.length()) {
            return name.substring(0, i - 1)
                       .toLowerCase(Locale.ROOT) + name.substring(i - 1);
        }

        return name.toLowerCase(Locale.ROOT);
    }

    private String capitalize(String name) {
        if (name == null || name.isEmpty()) {
            return "";
        }

        return Character.toUpperCase(name.charAt(0)) + name.substring(1);
    }

    /// Convert PascalCase to kebab-case.
    /// Examples: OrderService -> order-service, PlaceOrder -> place-order
    static String toKebabCase(String pascalCase) {
        if (pascalCase == null || pascalCase.isEmpty()) {
            return pascalCase;
        }

        var result = new StringBuilder();

        for (int i = 0; i < pascalCase.length(); i++) {
            char c = pascalCase.charAt(i);

            if (Character.isUpperCase(c)) {
                if (i > 0) {
                    result.append('-');
                }

                result.append(Character.toLowerCase(c));
            } else {
                result.append(c);
            }
        }

        return result.toString();
    }

    /// Compute the slice artifact coordinate string for resource cleanup.
    /// Format: "groupId:artifactId-kebab-case-slice-name"
    /// The slice's BASE coordinate — `groupId:artifactId-kebab(SliceName)`, two segments.
    ///
    /// NOT the runtime release identity, and deliberately not made into one (#892). The generated
    /// `stop()` passes this to `resources.releaseAll(...)`, but a deployed slice is identified by
    /// its `Artifact` — `groupId:artifactId:version`, three segments — and this processor has no
    /// version to emit: `SliceProcessor`'s `@SupportedOptions` carries `slice.groupId` and
    /// `slice.artifactId` only, and compile-time code cannot know the version a slice is deployed
    /// under in any case. EVERY generated `stop()` therefore carries a coordinate no registered
    /// scope can match — structurally, since this method emits exactly one colon and
    /// `Artifact.asString()` exactly two, and a Maven coordinate cannot contain a colon. No count
    /// is quoted: it is a function of which modules are built when it is taken.
    ///
    /// `SliceLoadingContext.SliceAwareResourceProvider.releaseAll` now substitutes the deployed
    /// `Artifact` string it already provisions under, so the argument emitted here is consulted
    /// only where that wrapper is absent — a context with no slice id, which provisions
    /// unattributed and releases nothing either way. Widening this to a versioned coordinate would
    /// restore exactly the two-independently-computed-strings shape that produced the defect.
    ///
    /// That warning is ENFORCED, not merely stated — a comment carries none of the verification of
    /// the code it sits in. A widened literal that agrees with the deployed artifact classifies as
    /// `EXACT` and is silent; one that has DRIFTED classifies as `FOREIGN` and is refused and logged
    /// at WARNING. Pinned by `SliceLoadingContextReleaseIdentityTest$AgreementClassification
    /// .between_isForeign_whenAWidenedGeneratorCoordinateHasDriftedFromTheDeployedVersion`.
    private String computeSliceArtifactCoordinate(String sliceName) {
        var options = processingEnv.getOptions();
        var groupId = options.getOrDefault("slice.groupId", "unknown");
        var artifactId = options.getOrDefault("slice.artifactId", "unknown");

        return groupId + ":" + artifactId + "-" + toKebabCase(sliceName);
    }

    /// Generate resource provisioning call: ctx.resources().provide(Type.class, "config.section")
    /// Publisher and stream resources require ProvisioningContext for runtime extensions.
    /// When the resource type differs from the parameter type (e.g., @PgSql persistence interfaces),
    /// wraps the connector in a factory call: InterfaceFactory.interface(connector).
    private String generateResourceProvideCall(DependencyModel resource,
                                               ImportTracker importTracker,
                                               Map<String, ResolvedTopicConstant> publisherBindings) {
        return resource.resourceQualifier()
                       .map(qualifier -> qualifier.isConfigurationSection()
                                         ? generateConfigSectionCall(resource, qualifier, importTracker)
                                         : generateStandardProvideCall(resource,
                                                                       qualifier,
                                                                       importTracker,
                                                                       publisherBindings))
                       .or("ctx.resources().provide(Object.class, \"unknown\")");
    }

    private String generateStandardProvideCall(DependencyModel resource,
                                               ResourceQualifierModel qualifier,
                                               ImportTracker importTracker,
                                               Map<String, ResolvedTopicConstant> publisherBindings) {
        var qualifiedTypeName = qualifier.resourceType().toString();
        var typeName = importTracker.use(qualifiedTypeName);
        var configSection = escapeJavaString(qualifier.configSection());
        // The else-arm's two-argument call still reaches the context overload at runtime:
        // `SliceLoadingContext.CompositeAwareResourceProvider` promotes it whenever a slice-composite is
        // present, and `CodecAwareResourceProvider` then injects the slice codec as Serializer/Deserializer
        // (#526) — which is how a resource's type-argument codecs reach it. Only publisher/stream resources
        // need the context spelled out here, because they carry a key extractor this generator computes.
        //
        // If that promotion ever stops happening, the result is a HARD provisioning refusal, not a silent
        // downgrade: `DurableEntityFactory.provision(config)` (context-free) refuses rather than rebuilding
        // the unfenced entity. That refusal is load-bearing — do not "fix" it into a fallback. (Read from
        // the code, not exercised: no test stands up a composite-absent node. The promotion itself IS
        // exercised — the 2026-08-10 forge run's entity could not have written without it.)
        var provideCall = resource.isPublisher() || resource.isStreamResource()
                          ? "ctx.resources().provide(" + typeName
                           + ".class, \"" + configSection
                           + "\", " + streamProvisioningContext(resource, importTracker)
                           + ")"
                          : "ctx.resources().provide(" + typeName + ".class, \"" + configSection + "\")";
        // Typed-topic publisher: wrap the provisioned Publisher in a TypedPublisher bound to the
        // single-source Topic<T> constant named by @ResourceQualifier(config = "<CONSTANT>") (#396),
        // and provision by the topic NAME resolved from that constant.
        if (resource.isPublisher()) {
            return Option.option(publisherBindings.get(qualifier.configSection()))
                         .map(constant -> typedPublisherProvideCall(typeName, constant, importTracker))
                         .or(provideCall);
        }
        // If resource type differs from parameter type, wrap in factory call
        // e.g., @PgSql AnalyticsPersistence -> provide PgSqlConnector, wrap via factory
        if (!qualifiedTypeName.equals(resource.interfaceQualifiedName())) {
            var factoryClass = importTracker.use(resource.interfaceQualifiedName() + "Factory");
            var factoryMethod = lowercaseFirst(resource.interfaceSimpleName());

            return provideCall + ".map(" + factoryClass + "::" + factoryMethod + ")";
        }

        return provideCall;
    }

    /// The provisioning context handed to a publisher / stream resource.
    ///
    /// A stream event type that declares a `@PartitionKey` component contributes the key extractor
    /// the stream runtime hashes to pick a partition (#507) — without it `DefaultStreamPublisher` /
    /// `PartitionedStreamAccess` fall back to round-robin and every multi-partition stream loses
    /// per-key ordering. Resources with no partition key (all topic publishers, and stream event
    /// types that declare none) keep the bare context.
    private String streamProvisioningContext(DependencyModel resource, ImportTracker importTracker) {
        return resource.partitionKey()
                       .map(component -> partitionKeyContext(component, importTracker))
                       .or("ProvisioningContext.provisioningContext()");
    }

    private String partitionKeyContext(AnnotatedComponent component, ImportTracker importTracker) {
        var keyType = importTracker.use(component.boxedComponentTypeName());
        var eventType = importTracker.use(component.ownerQualifiedName());

        return "ProvisioningContext.provisioningContext()"
             + ".withKeyExtractor((Fn1<" + keyType
             + ", " + eventType
             + ">) " + component.methodReference(eventType)
             + ")";
    }

    /// Provisioning call for a typed-topic publisher: provisions by the topic NAME resolved from the
    /// single-source `Topic<T>` constant (so the runtime derives the name from the constant, not a
    /// hand-written resources.toml `topic_name`) and wraps the provisioned `Publisher` in a
    /// `TypedPublisher` bound to that constant. Falls back to the constant identifier only for a
    /// cross-module constant whose name literal could not be read from source.
    private String typedPublisherProvideCall(String typeName,
                                             ResolvedTopicConstant constant,
                                             ImportTracker importTracker) {
        if (terraTarget()) {
            return "ctx.publisher(" + importTracker.use(constant.holderQualifiedName())
                 + "." + constant.fieldName()
                 + ")";
        }

        var section = escapeJavaString(constant.topicName().or(constant.configIdentifier()));
        var provideCall = "ctx.resources().provide(" + typeName
                        + ".class, \"" + section
                        + "\", ProvisioningContext.provisioningContext())";

        return provideCall + typedPublisherWrap(constant, importTracker);
    }

    /// The `.map(...)` fragment that wraps a provisioned `Publisher` in a `TypedPublisher` bound to
    /// its single-source `Topic<T>` constant.
    private static String typedPublisherWrap(ResolvedTopicConstant constant, ImportTracker importTracker) {
        var typedPublisher = importTracker.use("org.pragmatica.aether.slice.topic.TypedPublisher");
        var constantReference = importTracker.use(constant.holderQualifiedName()) + "." + constant.fieldName();

        return ".map(pub -> " + typedPublisher + ".typedPublisher(" + constantReference + ", pub))";
    }

    /// Generate config section parsing code for ConfigurationSection resources.
    ///
    /// Introspects the config record's factory method to find parameter names and types,
    /// then generates Result.all() calls that read each field from the config facade.
    ///
    /// Supported parameter types:
    ///   - Primitives: String, int, long, double, boolean → require* methods
    ///   - Optional primitives: Option<String> → getString wrapped in Result.success; Option<Integer>,
    ///     Option<Long>, Option<Double>, Option<Boolean> → get* directly (they answer Result<Option<T>>,
    ///     so a malformed value fails the chain, #1098)
    ///   - Collections: List<String> → requireStringList
    ///   - Value objects: any type with a JBCT factory `typeName(String) → Result<T>` → requireString + flatMap
    ///   - Optional value objects: Option<T> where T has a factory → getString + map with unwrap
    private String generateConfigSectionCall(DependencyModel resource,
                                             ResourceQualifierModel qualifier,
                                             ImportTracker importTracker) {
        var configSection = escapeJavaString(qualifier.configSection());
        var configTypeName = importTracker.use(resource.interfaceQualifiedName());
        var factoryParams = analyzeConfigRecordFactory(resource, importTracker);

        if (factoryParams.isEmpty()) {
            // No factory method found or no params — fall back to no-arg constructor via Result
            importTracker.use("org.pragmatica.lang.Result");

            return "Result.success(new " + configTypeName + "()).async()";
        }

        importTracker.use("org.pragmatica.lang.Result");
        var factoryMethod = lowercaseFirst(resource.interfaceSimpleName());
        var accessExprs = new ArrayList<String>();
        var leafNames = new ArrayList<String>();

        for (int i = 0; i < factoryParams.size(); i++) {
            var param = factoryParams.get(i);
            var tomlKey = camelToSnakeCase(param.name());

            accessExprs.add(param.configAccessExpression("ctx.config()", configSection, tomlKey));
            leafNames.add("c" + (i + 1));
        }

        if (accessExprs.size() > BatchedAll.MAX_FLAT_ARITY) {
            return BatchedAll.renderConfigExpression("Result",
                                                     accessExprs,
                                                     leafNames,
                                                     configTypeName,
                                                     factoryMethod,
                                                     ".async()");
        }

        var sb = new StringBuilder();

        sb.append("Result.all(\n");
        for (int i = 0; i < accessExprs.size(); i++) {
            var comma = (i < accessExprs.size() - 1)
                        ? ","
                        : "";

            sb.append("                ").append(accessExprs.get(i)).append(comma).append("\n");
        }

        sb.append("            ).flatMap(")
          .append(configTypeName)
          .append("::")
          .append(factoryMethod)
          .append(").async()");

        return sb.toString();
    }

    /// Analyze a config record's factory method to extract parameter names and types.
    private List<ConfigFieldParam> analyzeConfigRecordFactory(DependencyModel dep, ImportTracker importTracker) {
        var typeElement = elements.getTypeElement(dep.interfaceQualifiedName());

        if (typeElement == null) {
            return List.of();
        }

        var factoryMethodName = lowercaseFirst(dep.interfaceSimpleName());

        for (var enclosed : typeElement.getEnclosedElements()) {
            if (enclosed.getKind() != ElementKind.METHOD) {
                continue;
            }

            var method = (ExecutableElement) enclosed;

            if (!method.getModifiers().contains(Modifier.STATIC) || !method.getSimpleName()
                                                                           .toString()
                                                                           .equals(factoryMethodName)) {
                continue;
            }

            return method.getParameters()
                         .stream()
                         .map(p -> ConfigFieldParam.fromParameter(p, elements, types, importTracker))
                         .toList();
        }

        return List.of();
    }

    /// Determines config access strategy for a parameter type.
    private enum ConfigAccessKind {
        /// Primitive types: String, int, long, double, boolean → requireX(section, key)
        REQUIRED_PRIMITIVE,
        /// Optional primitives: Option<String> → Result.success(getString(section, key));
        /// Option<Integer>/Long/Double/Boolean → getX(section, key), already a Result<Option<T>>
        OPTIONAL_PRIMITIVE,
        /// String list: List<String> → requireStringList(section, key)
        REQUIRED_STRING_LIST,
        /// Value object with JBCT factory: requireString(section, key).flatMap(Type::factory)
        REQUIRED_VALUE_OBJECT,
        /// Optional value object: getString(section, key).fold(() -> success(none), s -> Type.factory(s).map(Option::some)),
        /// a Result<Option<T>> whose failure is the factory's own cause (#1429)
        OPTIONAL_VALUE_OBJECT
    }

    /// Represents a config record factory method parameter with full type analysis.
    private record ConfigFieldParam(String name,
                                    ConfigAccessKind kind,
                                    String facadeMethod,
                                    String valueObjectType,
                                    String valueObjectFactory) {
        /// Fully qualified, so the emitted expression needs no import and cannot collide with a user `Option`.
        private static final String OPTION_FQN = "org.pragmatica.lang.Option";

        static ConfigFieldParam fromParameter(javax.lang.model.element.VariableElement param,
                                              Elements elements,
                                              Types types,
                                              ImportTracker importTracker) {
            var paramName = param.getSimpleName().toString();
            var typeMirror = param.asType();
            var typeName = typeMirror.toString();

            return analyzeType(paramName, typeName, typeMirror, elements, types, importTracker);
        }

        private static ConfigFieldParam analyzeType(String paramName,
                                                    String typeName,
                                                    TypeMirror typeMirror,
                                                    Elements elements,
                                                    Types types,
                                                    ImportTracker importTracker) {
            // Check for Option<X> wrapper
            if (typeName.startsWith("org.pragmatica.lang.Option<")) {
                return analyzeOptionType(paramName, typeName, typeMirror, elements, types, importTracker);
            }
            // Check for List<String>
            if (typeName.equals("java.util.List<java.lang.String>")) {
                return new ConfigFieldParam(paramName,
                                            ConfigAccessKind.REQUIRED_STRING_LIST,
                                            "requireStringList",
                                            "",
                                            "");
            }
            // Check for primitive/boxed types
            var primitiveMethod = primitiveAccessMethod(typeName);

            if (primitiveMethod != null) {
                return new ConfigFieldParam(paramName, ConfigAccessKind.REQUIRED_PRIMITIVE, primitiveMethod, "", "");
            }
            // Check for value object with JBCT factory
            return analyzeValueObjectType(paramName, typeName, elements, importTracker);
        }

        private static ConfigFieldParam analyzeOptionType(String paramName,
                                                          String typeName,
                                                          TypeMirror typeMirror,
                                                          Elements elements,
                                                          Types types,
                                                          ImportTracker importTracker) {
            var innerTypeName = extractOptionInnerType(typeName);
            var optionalPrimitiveMethod = optionalPrimitiveAccessMethod(innerTypeName);

            if (optionalPrimitiveMethod != null) {
                return new ConfigFieldParam(paramName,
                                            ConfigAccessKind.OPTIONAL_PRIMITIVE,
                                            optionalPrimitiveMethod,
                                            "",
                                            "");
            }
            // Optional value object: Option<Url> → getString folded into Result<Option<Url>> via the factory
            var voInfo = findValueObjectFactory(innerTypeName, elements);

            if (voInfo != null) {
                var voType = importTracker.use(innerTypeName);

                return new ConfigFieldParam(paramName,
                                            ConfigAccessKind.OPTIONAL_VALUE_OBJECT,
                                            "getString",
                                            voType,
                                            voInfo.factoryMethodName());
            }
            // Unknown optional type — fall back to optional string
            return new ConfigFieldParam(paramName, ConfigAccessKind.OPTIONAL_PRIMITIVE, "getString", "", "");
        }

        private static ConfigFieldParam analyzeValueObjectType(String paramName,
                                                               String typeName,
                                                               Elements elements,
                                                               ImportTracker importTracker) {
            var voInfo = findValueObjectFactory(typeName, elements);

            if (voInfo != null) {
                var voType = importTracker.use(typeName);

                return new ConfigFieldParam(paramName,
                                            ConfigAccessKind.REQUIRED_VALUE_OBJECT,
                                            "requireString",
                                            voType,
                                            voInfo.factoryMethodName());
            }
            // Unknown type without factory — fall back to requireString
            return new ConfigFieldParam(paramName, ConfigAccessKind.REQUIRED_PRIMITIVE, "requireString", "", "");
        }

        /// Extract inner type name from Option<X> type string.
        private static String extractOptionInnerType(String optionTypeName) {
            var prefix = "org.pragmatica.lang.Option<";

            if (optionTypeName.startsWith(prefix) && optionTypeName.endsWith(">")) {
                return optionTypeName.substring(prefix.length(), optionTypeName.length() - 1);
            }

            return optionTypeName;
        }

        /// Returns ConfigFacade require* method for primitive/boxed types, or null if not a primitive.
        private static String primitiveAccessMethod(String typeName) {
            return switch (typeName) {
                case "java.lang.String" -> "requireString";
                case "int", "java.lang.Integer" -> "requireInt";
                case "long", "java.lang.Long" -> "requireLong";
                case "double", "java.lang.Double" -> "requireDouble";
                case "boolean", "java.lang.Boolean" -> "requireBoolean";
                default -> null;
            };
        }

        /// Returns ConfigFacade get* method for optional primitive types, or null if not a primitive.
        private static String optionalPrimitiveAccessMethod(String innerTypeName) {
            return switch (innerTypeName) {
                case "java.lang.String" -> "getString";
                case "java.lang.Integer" -> "getInt";
                case "java.lang.Long" -> "getLong";
                case "java.lang.Double" -> "getDouble";
                case "java.lang.Boolean" -> "getBoolean";
                default -> null;
            };
        }

        /// Check if a type has a JBCT factory method: static typeName(String) returning Result<T>.
        private static ValueObjectInfo findValueObjectFactory(String qualifiedName, Elements elements) {
            var typeElement = elements.getTypeElement(qualifiedName);

            if (typeElement == null) {
                return null;
            }

            var simpleName = typeElement.getSimpleName().toString();
            var factoryName = lowercaseFirstStatic(simpleName);

            for (var enclosed : typeElement.getEnclosedElements()) {
                if (enclosed.getKind() != ElementKind.METHOD) {
                    continue;
                }

                var method = (ExecutableElement) enclosed;

                if (!method.getModifiers().contains(Modifier.STATIC) || !method.getSimpleName()
                                                                               .toString()
                                                                               .equals(factoryName) || method.getParameters()
                                                                                                             .size() != 1) {
                    continue;
                }

                var paramType = method.getParameters().getFirst().asType().toString();

                if (!"java.lang.String".equals(paramType)) {
                    continue;
                }

                var returnType = method.getReturnType().toString();

                if (returnType.startsWith("org.pragmatica.lang.Result<")) {
                    return new ValueObjectInfo(factoryName);
                }
            }

            return null;
        }

        private static String lowercaseFirstStatic(String name) {
            if (name == null || name.isEmpty()) {
                return "";
            }

            int i = 0;

            while (i < name.length() && Character.isUpperCase(name.charAt(i))) {
                i++;
            }

            if (i == 0) {
                return name;
            }

            if (i == name.length() || i == 1) {
                return name.substring(0, i)
                           .toLowerCase(Locale.ROOT) + name.substring(i);
            }

            return name.substring(0, i - 1)
                       .toLowerCase(Locale.ROOT) + name.substring(i - 1);
        }

        /// Generates the full config access expression for use inside Result.all().
        ///
        /// @param configPrefix the config facade access expression (e.g. "ctx.config()" or "config")
        String configAccessExpression(String configPrefix, String section, String tomlKey) {
            var configCall = configPrefix + "." + facadeMethod + "(\"" + section + "\", \"" + tomlKey + "\")";

            return switch (kind) {
                case REQUIRED_PRIMITIVE, REQUIRED_STRING_LIST -> configCall;
                // #1098: the typed get* answer Result<Option<T>> — a malformed value is a failure
                // that must reach Result.all; only getString is a bare Option<String> to wrap.
                case OPTIONAL_PRIMITIVE -> "getString".equals(facadeMethod)
                                           ? "Result.success(" + configCall + ")"
                                           : configCall;
                case REQUIRED_VALUE_OBJECT -> configCall + ".flatMap(" + valueObjectType + "::" + valueObjectFactory + ")";
                // #1429: a present but invalid value fails the chain with the factory's own cause, as the
                // typed get* readers do since #1098; nothing validates it earlier, so it must never be unwrapped.
                case OPTIONAL_VALUE_OBJECT -> configCall + ".fold(() -> Result.<" + OPTION_FQN + "<" + valueObjectType + ">>success(" + OPTION_FQN + ".none()), s -> " + valueObjectType + "." + valueObjectFactory + "(s).map(" + OPTION_FQN + "::some))";
            };
        }
    }

    /// Info about a detected JBCT value object factory method.
    private record ValueObjectInfo(String factoryMethodName) {}

    /// Convert camelCase to snake_case for TOML key mapping.
    /// Examples: enableTls -> enable_tls, maxRetries -> max_retries
    private static String camelToSnakeCase(String camelCase) {
        if (camelCase == null || camelCase.isEmpty()) {
            return "";
        }

        var sb = new StringBuilder();

        sb.append(Character.toLowerCase(camelCase.charAt(0)));
        for (int i = 1; i < camelCase.length(); i++) {
            char c = camelCase.charAt(i);

            if (Character.isUpperCase(c)) {
                sb.append('_');
                sb.append(Character.toLowerCase(c));
            } else {
                sb.append(c);
            }
        }

        return sb.toString();
    }

    /// Holds info needed to generate a TypeCodec entry for a single serializable type. `tagName` is the name its wire
    /// tag derives from: the type's own name, except for a dependency proxy's payload record, which takes the tag of the
    /// record the callee decodes it as.
    private record CodecTypeEntry(String qualifiedName,
                                  String simpleName,
                                  CodecTypeKind kind,
                                  List<ComponentInfo> components,
                                  boolean hasUnknownSentinel,
                                  String tagName) {
        List<BinaryBodyEmitter.Field> fields() {
            return components.stream()
                             .map(ComponentInfo::toField)
                             .toList();
        }

        static CodecTypeEntry record(String qualifiedName, String simpleName, List<ComponentInfo> components) {
            return new CodecTypeEntry(qualifiedName, simpleName, CodecTypeKind.RECORD, components, false, qualifiedName);
        }

        /// A record encoded under another record's tag (#2157 A6-1): the bytes it writes are read as that record.
        static CodecTypeEntry recordTaggedAs(String qualifiedName,
                                             String simpleName,
                                             List<ComponentInfo> components,
                                             String tagName) {
            return new CodecTypeEntry(qualifiedName, simpleName, CodecTypeKind.RECORD, components, false, tagName);
        }

        static CodecTypeEntry enumType(String qualifiedName, String simpleName, boolean hasUnknownSentinel) {
            return new CodecTypeEntry(qualifiedName,
                                      simpleName,
                                      CodecTypeKind.ENUM,
                                      List.of(),
                                      hasUnknownSentinel,
                                      qualifiedName);
        }

        static CodecTypeEntry opaque(String qualifiedName, String simpleName) {
            return new CodecTypeEntry(qualifiedName, simpleName, CodecTypeKind.OPAQUE, List.of(), false, qualifiedName);
        }
    }

    private static final String CODEC_BODY_INDENT = "                            ";

    private enum CodecTypeKind {
        RECORD,
        ENUM,
        OPAQUE
    }

    /// A record component of a codec entry: its name, the source type a dispatched value is cast to, and how the shared
    /// body emitter writes and reads it. `kind` follows from the qualified type, before the import tracker shortens it.
    private record ComponentInfo(String name, String typeName, FieldKind kind) {
        BinaryBodyEmitter.Field toField() {
            return new BinaryBodyEmitter.Field(name, kind, null, typeName);
        }
    }

    private ComponentInfo componentInfo(String name, String qualifiedTypeName, ImportTracker importTracker) {
        return new ComponentInfo(name, importTracker.use(qualifiedTypeName), FieldKind.ofTypeName(qualifiedTypeName));
    }

    /// Generate the codec() override for the adapter record.
    /// Returns a SliceCodec composed from TypeCodec entries for all user-defined types this slice transmits.
    private void generateCodecOverride(PrintWriter out,
                                       SliceModel model,
                                       Map<String, List<ProxyMethodInfo>> proxyMethodsCache,
                                       ImportTracker importTracker) {
        var plan = collectCodecPlan(model, proxyMethodsCache, importTracker);
        var codecEntries = plan.entries();

        reportTagCollisions(model, codecEntries);
        out.println();
        out.println("            @Override");
        out.println("            public SliceCodec codec(SliceCodec parent) {");
        if (plan.isEmpty()) {
            out.println("                return parent;");
            out.println("            }");

            return;
        }

        out.println("                return SliceCodec.sliceCodec(parent, List.of(");
        for (int i = 0; i < codecEntries.size(); i++) {
            var comma = (i < codecEntries.size() - 1)
                        ? ","
                        : "";

            generateTypeCodecEntry(out, codecEntries.get(i), comma);
        }

        out.println(plan.requiredTypes().isEmpty()
                    ? "                ));"
                    : "                ),");
        generateRequiredTypesArgument(out, plan.requiredTypes(), importTracker);
        out.println("            }");
    }

    /// Fail the build when two types in this slice's registry derive the same wire tag.
    ///
    /// This is the check moved as early as it can go. The registry itself rejects the collision at
    /// slice LOAD (`SliceCodec#validateAndSetTag`), which is correct but late: the developer learns
    /// about it from a deploy, not from `mvn install`. The collision domain is one slice's registry —
    /// each slice layers directly over the shared system parent (`DependencyResolver#resolveWithContext`),
    /// so two slices in a blueprint never see each other's types, and a slice type can never reach a
    /// system tag because the two ranges are disjoint. That leaves this list, which the processor
    /// already holds in full.
    ///
    /// The remedy is a rename: the tag is derived from the fully-qualified name, and `@Codec(tag = ...)`
    /// is not read by this generator.
    private void reportTagCollisions(SliceModel model, List<CodecTypeEntry> codecEntries) {
        var byTag = new LinkedHashMap<Integer, String>();

        for (var entry : codecEntries) {
            var name = entry.tagName();
            var existing = byTag.putIfAbsent(CodecTagSpace.hashedTag(name), name);

            if (existing != null && !existing.equals(name)) {
                processingEnv.getMessager()
                             .printMessage(Diagnostic.Kind.ERROR,
                                           "Codec tag collision in slice %s: %s and %s both derive tag %d. Wire tags come from the fully-qualified type name, so rename one of them.".formatted(model.simpleName(),
                                                                                                                                                                                                existing,
                                                                                                                                                                                                name,
                                                                                                                                                                                                CodecTagSpace.hashedTag(name)));
            }
        }
    }

    /// Emit the startup checklist argument of `sliceCodec(parent, codecs, requiredTypes)`.
    ///
    /// These are types the slice must be able to serialize but whose codecs cannot be generated
    /// here — the node has to supply them (`@CodecFor`). Listing them makes their absence fail at
    /// slice load, naming the type, instead of at the first write with `No codec registered`.
    private void generateRequiredTypesArgument(PrintWriter out,
                                               List<String> requiredTypes,
                                               ImportTracker importTracker) {
        if (requiredTypes.isEmpty()) {
            return;
        }

        var classLiterals = requiredTypes.stream().map(name -> name + ".class").collect(Collectors.joining(", "));

        out.println("                    " + importTracker.use("java.util.Set") + ".of(" + classLiterals + "));");
    }

    /// Emit one `TypeCodec` entry. The lambdas are only the frame around the body statements, which come from
    /// [BinaryBodyEmitter]: this factory has no writer or reader of its own (#3920), so a frame is read exactly as the
    /// codec processor's standalone codecs read it, and a field tag that disagrees with the declared type is refused
    /// with `TagMismatchException`.
    private void generateTypeCodecEntry(PrintWriter out, CodecTypeEntry entry, String comma) {
        // Fully-qualify type references: the codec() body lives inside the slice adapter record, which
        // implements the host slice interface. The host's nested Request/Response are inherited member
        // types that shadow single-type imports (JLS 6.5.5.2), so a simple name for an injected slice's
        // Request/Response would silently resolve to the host's types. FQN is always valid and avoids this.
        var name = entry.qualifiedName();

        out.println("                    new SliceCodec.TypeCodec<" + name + ">(" + name + ".class,");
        out.println("                        SliceCodec.deterministicTag(\"" + escapeJavaString(entry.tagName())
                   + "\"),");
        out.println("                        (codec, buf, val) -> {");
        writeBodyStatements(out, entry);
        out.println("                        },");
        out.println("                        (codec, buf) -> {");
        readBodyStatements(out, entry);
        out.println("                        })" + comma);
    }

    private void writeBodyStatements(PrintWriter out, CodecTypeEntry entry) {
        switch (entry.kind()) {
            case RECORD -> BinaryBodyEmitter.writeRecordBody(out, CODEC_BODY_INDENT, "val", entry.fields());
            case ENUM -> BinaryBodyEmitter.writeEnumBody(out, CODEC_BODY_INDENT, "val");
            case OPAQUE -> BinaryBodyEmitter.writeDispatchedBody(out, CODEC_BODY_INDENT, "val");
        }
    }

    private void readBodyStatements(PrintWriter out, CodecTypeEntry entry) {
        // #964: never the raw values()[readCompact(buf)] index. An ordinal past this node's values() array threw
        // AIOOBE, both transport boundaries caught it, and the message was dropped silently and permanently. Which
        // form is emitted depends on whether the application enum can represent a value it does not know, see
        // declaresUnknownSentinel; the emitter takes that as `hasUnknownSentinel`.
        switch (entry.kind()) {
            case RECORD -> BinaryBodyEmitter.readRecordBody(out,
                                                            CODEC_BODY_INDENT,
                                                            entry.qualifiedName(),
                                                            entry.fields());
            case ENUM -> BinaryBodyEmitter.readEnumBody(out,
                                                        CODEC_BODY_INDENT,
                                                        entry.qualifiedName(),
                                                        entry.hasUnknownSentinel());
            case OPAQUE -> BinaryBodyEmitter.readDispatchedBody(out, CODEC_BODY_INDENT, entry.qualifiedName());
        }
    }

    /// The two products of a codec sweep: the entries whose codecs this factory generates, and the
    /// checklist of types it cannot generate but the slice still needs registered somewhere.
    private record CodecPlan(List<CodecTypeEntry> entries, List<String> requiredTypes) {
        boolean isEmpty() {
            return entries.isEmpty() && requiredTypes.isEmpty();
        }
    }

    /// Collect TypeCodec entries for all serializable types in this slice.
    /// Includes method parameter types, response types, multi-param request records, publisher message
    /// types, and the type arguments of resource-qualified factory parameters.
    /// Skips what the runtime already registers (see [#isProvidedByRuntime]).
    private CodecPlan collectCodecPlan(SliceModel model,
                                       Map<String, List<ProxyMethodInfo>> proxyMethodsCache,
                                       ImportTracker importTracker) {
        var seen = new LinkedHashSet<String>();
        var entries = new ArrayList<CodecTypeEntry>();
        var requiredTypes = new ArrayList<String>();

        for (var method : model.methods()) {
            collectParameterCodecEntries(method, model, importTracker, seen, entries, requiredTypes);
            collectResponseCodecEntry(method, importTracker, seen, entries, requiredTypes);
        }

        collectPublisherMessageCodecEntries(model, importTracker, seen, entries, requiredTypes);
        collectStreamEventCodecEntries(model, importTracker, seen, entries, requiredTypes);
        collectDependencyProxyCodecEntries(model, proxyMethodsCache, importTracker, seen, entries, requiredTypes);
        // Last: a type already reachable from a method signature keeps the entry that walk produced.
        collectResourceTypeArgumentCodecEntries(model, importTracker, seen, entries, requiredTypes);

        return new CodecPlan(entries, requiredTypes);
    }

    /// Collect codec entries for the type arguments of resource-qualified factory parameters.
    ///
    /// A resource such as `DurableEntity<String, OrderState, OrderCommand>` serializes its type arguments through
    /// the slice codec, yet the author never names them in a slice method signature — the fixture
    /// this was found on deliberately keeps entity state off the HTTP boundary. Walking
    /// `model.methods()` alone therefore leaves the state type without a codec and the first write
    /// fails with `No codec registered`. The parameter's `DeclaredType` carries the arguments, so
    /// collect ALL of them: key and state are both encoded.
    ///
    /// Subsumes the `Publisher<T>` / `StreamPublisher<T>` / `StreamAccess<T>` sweeps above; the
    /// shared `seen` set makes the overlap idempotent.
    private void collectResourceTypeArgumentCodecEntries(SliceModel model,
                                                         ImportTracker importTracker,
                                                         Set<String> seen,
                                                         List<CodecTypeEntry> entries,
                                                         List<String> requiredTypes) {
        for (var dep : model.dependencies()) {
            if (dep.isResource() && !dep.isConfigurationSection()) {
                collectTypeArguments(dep.interfaceType(), importTracker, seen, entries, requiredTypes);
            }
        }
    }

    private void collectTypeArguments(TypeMirror resourceType,
                                      ImportTracker importTracker,
                                      Set<String> seen,
                                      List<CodecTypeEntry> entries,
                                      List<String> requiredTypes) {
        if (! (resourceType instanceof DeclaredType dt)) {
            return;
        }

        for (var typeArgument : dt.getTypeArguments()) {
            addResourceTypeArgumentEntry(typeArgument, importTracker, seen, entries, requiredTypes);
        }
    }

    private void addResourceTypeArgumentEntry(TypeMirror typeArgument,
                                              ImportTracker importTracker,
                                              Set<String> seen,
                                              List<CodecTypeEntry> entries,
                                              List<String> requiredTypes) {
        // Type variables and wildcards name no class, so there is nothing to register and nothing to
        // check for at startup either.
        if (! (typeArgument instanceof DeclaredType dt) || !(dt.asElement() instanceof TypeElement te)) {
            return;
        }

        var qualifiedName = getQualifiedTypeName(typeArgument);
        // What the runtime already registers needs neither generation nor a checklist entry.
        if (isProvidedByRuntime(qualifiedName) || !seen.add(qualifiedName)) {
            return;
        }
        // A SEALED interface names no codec of its own, but its permitted subclasses do. Without this
        // recursion a sealed command hierarchy (`Mutator` variants) landed in `requiredTypes` with no
        // codec generated for any variant, so the type checked out at compile time and failed at the
        // first attempt to put one on the wire. Each variant is a record and takes the branch below;
        // every variant is its own registered codec type, so the TAG is already the discriminator and
        // no new wire concept is needed.
        if (!te.getPermittedSubclasses().isEmpty()) {
            for (var permitted : te.getPermittedSubclasses()) {
                addResourceTypeArgumentEntry(permitted, importTracker, seen, entries, requiredTypes);
            }

            return;
        }

        if (te.getKind() != ElementKind.RECORD && te.getKind() != ElementKind.ENUM) {
            requiredTypes.add(qualifiedName);

            return;
        }

        entries.add(buildCodecEntryFromElement(te, qualifiedName, importTracker.use(qualifiedName), importTracker));
    }

    private void collectParameterCodecEntries(MethodModel method,
                                              SliceModel model,
                                              ImportTracker importTracker,
                                              Set<String> seen,
                                              List<CodecTypeEntry> entries,
                                              List<String> requiredTypes) {
        if (method.hasNoParams()) {
            return;
        }

        if (method.hasSingleParam()) {
            addCodecEntry(method.parameters().getFirst().type(),
                          importTracker,
                          seen,
                          entries,
                          requiredTypes);
        } else {
            // Multi-param: the generated request record — we know its components from the method parameters
            var requestRecordName = capitalize(method.name()) + "Request";
            var fqn = model.packageName() + "." + model.simpleName() + "Factory." + requestRecordName;

            if (seen.add(fqn)) {
                var components = method.parameters()
                                       .stream()
                                       .map(p -> componentInfo(p.name(),
                                                               getQualifiedTypeName(p.type()),
                                                               importTracker))
                                       .toList();

                entries.add(CodecTypeEntry.record(fqn, requestRecordName, components));
            }
            // Also include individual user-defined parameter types
            for (var param : method.parameters()) {
                addCodecEntry(param.type(), importTracker, seen, entries, requiredTypes);
            }
        }

        if (hasWireRequestRecord(method)) {
            var wireRecordName = wireRequestRecordName(method);
            var wireFqn = model.packageName() + "." + model.simpleName() + "Factory." + wireRecordName;

            if (seen.add(wireFqn)) {
                var components = method.wireParameters()
                                       .stream()
                                       .map(p -> componentInfo(p.name(),
                                                               getQualifiedTypeName(p.type()),
                                                               importTracker))
                                       .toList();

                entries.add(CodecTypeEntry.record(wireFqn, wireRecordName, components));
            }
        }
    }

    private void collectResponseCodecEntry(MethodModel method,
                                           ImportTracker importTracker,
                                           Set<String> seen,
                                           List<CodecTypeEntry> entries,
                                           List<String> requiredTypes) {
        addCodecEntry(method.responseType(), importTracker, seen, entries, requiredTypes);
    }

    private void collectPublisherMessageCodecEntries(SliceModel model,
                                                     ImportTracker importTracker,
                                                     Set<String> seen,
                                                     List<CodecTypeEntry> entries,
                                                     List<String> requiredTypes) {
        for (var dep : model.dependencies()) {
            if (dep.isPublisher()) {
                dep.publisherMessageType()
                   .onPresent(msgType -> addCodecEntryByName(msgType, importTracker, seen, entries, requiredTypes));
            }
        }
    }

    private void collectStreamEventCodecEntries(SliceModel model,
                                                ImportTracker importTracker,
                                                Set<String> seen,
                                                List<CodecTypeEntry> entries,
                                                List<String> requiredTypes) {
        // From StreamPublisher<T> and StreamAccess<T> dependencies
        for (var dep : model.dependencies()) {
            if (dep.isStreamResource()) {
                dep.streamEventType()
                   .onPresent(eventType -> addCodecEntryByName(eventType, importTracker, seen, entries, requiredTypes));
            }
        }
        // From stream subscription methods
        for (var method : model.streamSubscriptionMethods()) {
            method.streamConsumerEventType()
                  .onPresent(eventType -> addCodecEntryByName(eventType, importTracker, seen, entries, requiredTypes));
        }
    }

    private void collectDependencyProxyCodecEntries(SliceModel model,
                                                    Map<String, List<ProxyMethodInfo>> proxyMethodsCache,
                                                    ImportTracker importTracker,
                                                    Set<String> seen,
                                                    List<CodecTypeEntry> entries,
                                                    List<String> requiredTypes) {
        for (var methodList : proxyMethodsCache.values()) {
            for (var method : methodList) {
                addCodecEntryByName(method.responseType(), importTracker, seen, entries, requiredTypes);
                for (var param : method.params()) {
                    addCodecEntryByName(param.type(), importTracker, seen, entries, requiredTypes);
                }

                addProxyPayloadRecordCodecEntry(model, method, importTracker, seen, entries);
            }
        }
    }

    /// #2157 A6-1: a multi-parameter payload leaves this slice as its factory-level proxy record, so this slice's codec
    /// must encode it, under the callee's tag for the record it decodes the payload as. Without the entry the call fails
    /// with `No codec registered` before it is sent.
    private void addProxyPayloadRecordCodecEntry(SliceModel model,
                                                 ProxyMethodInfo method,
                                                 ImportTracker importTracker,
                                                 Set<String> seen,
                                                 List<CodecTypeEntry> entries) {
        var fqn = model.packageName() + "." + model.simpleName() + "Factory." + method.requestRecordName();

        if (!method.hasPayloadRecord() || !seen.add(fqn)) {
            return;
        }

        var components = method.wireParams()
                               .stream()
                               .map(p -> componentInfo(p.name(),
                                                       p.type(),
                                                       importTracker))
                               .toList();

        entries.add(CodecTypeEntry.recordTaggedAs(fqn,
                                                  method.requestRecordName(),
                                                  components,
                                                  method.receiverRecordName()));
    }

    /// Add a codec entry from a TypeMirror — can inspect the actual TypeElement for record/enum info.
    private void addCodecEntry(TypeMirror type,
                               ImportTracker importTracker,
                               Set<String> seen,
                               List<CodecTypeEntry> entries,
                               List<String> requiredTypes) {
        var qualifiedName = getQualifiedTypeName(type);

        if (isProvidedByRuntime(qualifiedName) || !seen.add(qualifiedName)) {
            return;
        }

        if (type instanceof DeclaredType dt && dt.asElement() instanceof TypeElement te) {
            addSweptType(te, qualifiedName, importTracker, entries, requiredTypes);

            return;
        }

        // An array, or any other type with no class element: concrete, with nothing to generate (C-4029-6).
        requiredTypes.add(qualifiedName);
    }

    /// Add a codec entry from a type name string — looks up the TypeElement via elements utility. The name is erased
    /// first: a dependency proxy's types arrive as javac's type text, which spells the type arguments
    /// (`java.util.List<java.lang.String>`), while the sweep names a class, and a class literal takes no arguments.
    private void addCodecEntryByName(String typeName,
                                     ImportTracker importTracker,
                                     Set<String> seen,
                                     List<CodecTypeEntry> entries,
                                     List<String> requiredTypes) {
        var qualifiedName = erasedName(typeName);

        if (isProvidedByRuntime(qualifiedName) || !seen.add(qualifiedName)) {
            return;
        }

        // No element: an array name, or any other name javac cannot resolve to a class. Concrete, with nothing to
        // generate (C-4029-6).
        Option.option(elements.getTypeElement(qualifiedName))
              .onPresent(te -> addSweptType(te, qualifiedName, importTracker, entries, requiredTypes))
              .onEmpty(() -> requiredTypes.add(qualifiedName));
    }

    /// C-4029-6: where a type the runtime registers no codec for goes. A record or an enum gets a generated codec; an
    /// interface or an abstract class gets an OPAQUE entry, which dispatches on the value's runtime class. Any other
    /// class is concrete with nothing to generate: an OPAQUE entry for it would dispatch back to itself and overflow
    /// the stack at the first write, so it goes on the startup checklist instead, where the load check resolves it
    /// through a registered supertype codec (`ArrayList` through `List`) or refuses the load, naming it (`UUID`).
    private void addSweptType(TypeElement te,
                              String qualifiedName,
                              ImportTracker importTracker,
                              List<CodecTypeEntry> entries,
                              List<String> requiredTypes) {
        if (te.getKind() == ElementKind.RECORD || te.getKind() == ElementKind.ENUM || isAbstract(te)) {
            entries.add(buildCodecEntryFromElement(te, qualifiedName, importTracker.use(qualifiedName), importTracker));

            return;
        }

        requiredTypes.add(qualifiedName);
    }

    private static boolean isAbstract(TypeElement te) {
        return te.getKind()
                 .isInterface() || te.getModifiers()
                                     .contains(Modifier.ABSTRACT);
    }

    /// The type name without its type arguments: `java.util.List<java.lang.String>[]` becomes `java.util.List[]`.
    private static String erasedName(String typeName) {
        var erased = new StringBuilder();
        var depth = 0;

        for (var ch : typeName.toCharArray()) {
            if (ch == '<') {
                depth++;
            } else if (ch == '>') {
                depth--;
            } else if (depth == 0) {
                erased.append(ch);
            }
        }

        return erased.toString();
    }

    /// Whether an application enum can represent a value this node does not know (#964).
    ///
    /// Framework `@Codec` enums are REQUIRED to declare a last `UNKNOWN` by `CodecProcessor`, because
    /// they are the cluster's own protocol: a node has to keep parsing a consensus or membership
    /// message whose enum field it cannot read. Slice enums are APPLICATION types, so the same rule
    /// would be an API tax on every enum an author ever puts in a durable entity. Here it is opt-in:
    /// declare `UNKNOWN` last and an unrecognised ordinal decodes to it with the rest of the message
    /// intact; leave it off and the decode fails with a typed exception naming the enum and the
    /// ordinal, which drops the message exactly as before but ATTRIBUTABLY.
    ///
    /// To make it mandatory for slice enums too, turn the warning below into a
    /// `Diagnostic.Kind.ERROR` — the generator already emits the correct call for both shapes.
    private boolean declaresUnknownSentinel(TypeElement te) {
        var constants = te.getEnclosedElements()
                          .stream()
                          .filter(enclosed -> enclosed.getKind() == ElementKind.ENUM_CONSTANT)
                          .map(enclosed -> enclosed.getSimpleName()
                                                   .toString())
                          .toList();

        if (!constants.isEmpty() && "UNKNOWN".equals(constants.getLast())) {
            return true;
        }

        processingEnv.getMessager()
                     .printMessage(Diagnostic.Kind.WARNING,
                                   "Enum " + te.getQualifiedName()
                                  + " crosses the wire as an ordinal but declares no UNKNOWN sentinel,"
                                  + " so a node running an older copy of it cannot decode a constant added"
                                  + " later — the whole message is dropped, with a named error rather than"
                                  + " silently (#964). Append UNKNOWN as the LAST constant to have"
                                  + " unrecognised values decode to it and keep the rest of the message.",
                                   te);

        return false;
    }

    private CodecTypeEntry buildCodecEntryFromElement(TypeElement te,
                                                      String qualifiedName,
                                                      String simpleName,
                                                      ImportTracker importTracker) {
        if (te.getKind() == ElementKind.ENUM) {
            return CodecTypeEntry.enumType(qualifiedName, simpleName, declaresUnknownSentinel(te));
        }

        if (te.getKind() == ElementKind.RECORD) {
            var components = te.getRecordComponents()
                               .stream()
                               .map(rc -> componentInfo(rc.getSimpleName().toString(),
                                                        getQualifiedTypeName(rc.asType()),
                                                        importTracker))
                               .toList();

            return CodecTypeEntry.record(qualifiedName, simpleName, components);
        }

        return CodecTypeEntry.opaque(qualifiedName, simpleName);
    }

    private String getQualifiedTypeName(TypeMirror type) {
        if (type instanceof DeclaredType dt) {
            return dt.asElement()
                     .toString();
        }

        return type.toString();
    }

    /// A type the runtime already serializes, so the sweep neither generates a codec for it nor lists it (C-4029-5b):
    /// one `FrameworkCodecs` registers (read through [RuntimeCodecs], no list here); `void` or a primitive (javac's
    /// `TypeKind`, see [ProvidedTypes]), whose value crosses the wire as its registered box; or a sealed type whose
    /// every permitted subclass is provided. `FrameworkCodecs` registers the variants, never the sealed parent, so the
    /// last rule is what covers `Option` (through `Some` and `None`) and `Result` (through `Success` and `Failure`).
    /// A platform type the registry does not hold is swept like any other: `DayOfWeek` gets a generated ENUM codec.
    private boolean isProvidedByRuntime(String typeName) {
        return RuntimeCodecs.isRegistered(typeName) || ProvidedTypes.isPrimitiveOrVoid(typeName)
               || hasOnlyProvidedVariants(typeName);
    }

    // An array is never sealed, and its name is no element name to look up.
    private boolean hasOnlyProvidedVariants(String typeName) {
        return !typeName.endsWith("[]") && Option.option(elements.getTypeElement(typeName))
                                                 .map(TypeElement::getPermittedSubclasses)
                                                 .filter(permitted -> !permitted.isEmpty())
                                                 .map(this::allProvidedByRuntime)
                                                 .or(false);
    }

    private boolean allProvidedByRuntime(List<? extends TypeMirror> types) {
        return types.stream()
                    .allMatch(type -> isProvidedByRuntime(getQualifiedTypeName(type)));
    }

    /// Generate the notifyConfigUpdate static method for config runtime notification.
    ///
    /// Generates a method that parses config sections and calls update methods on the slice
    /// only when the parsed config differs from the previous value (diff detection at call site).
    private void generateNotifyConfigUpdateMethod(PrintWriter out,
                                                  SliceModel model,
                                                  ImportTracker importTracker,
                                                  boolean jsonSettings) {
        var sliceName = model.simpleName();
        var factoryName = sliceName + "Factory";

        if (model.hasConfigUpdateSubscriptions()) {
            out.println("    private static final Logger configLog = LoggerFactory.getLogger(" + factoryName
                       + ".class);");
            out.println();
        }

        out.println("    public static void notifyConfigUpdate(Object sliceInstance, String section, ConfigFacade config) {");
        if (jsonSettings) {
            // The handle re-reads the slice's configuration itself; `config` is not needed.
            out.println("        if (\"json\".equals(section) && sliceInstance instanceof Slice deployed) {");
            out.println("            deployed.jsonCodecSettings().refresh();");
            out.println("        }");
        }

        for (var method : model.configUpdateMethods()) {
            for (var configSub : method.reactiveOfCategory("config-update")) {
                var configSection = escapeJavaString(configSub.qualifier().configSection());

                generateConfigUpdateBranch(out, model, method, configSection, sliceName, importTracker);
            }
        }

        out.println("    }");
    }

    private void generateConfigUpdateBranch(PrintWriter out,
                                            SliceModel model,
                                            MethodModel method,
                                            String configSection,
                                            String sliceName,
                                            ImportTracker importTracker) {
        var paramType = method.parameters().getFirst().type().toString();
        var configTypeName = importTracker.use(paramType);
        var configDep = findConfigDependencyForType(model, paramType);

        out.println("        if (\"" + configSection + "\".equals(section)) {");
        out.println("            var parsed = " + generateConfigParseExpression(configDep,
                                                                                configSection,
                                                                                configTypeName,
                                                                                importTracker)
                   + ";");
        out.println("            parsed.onSuccess(c -> ((" + sliceName + ") sliceInstance)." + method.name() + "(c));");
        out.println("            parsed.onFailure(cause -> configLog.warn(\"Config parse failed for section {}: {}\", section, cause.message()));");
        out.println("        }");
    }

    private String generateConfigParseExpression(Option<DependencyModel> configDep,
                                                 String configSection,
                                                 String configTypeName,
                                                 ImportTracker importTracker) {
        return configDep.fold(() -> "Result.success(new " + configTypeName + "())",
                              dep -> generateConfigParseFromDep(dep, configSection, configTypeName, importTracker));
    }

    private String generateConfigParseFromDep(DependencyModel dep,
                                              String configSection,
                                              String configTypeName,
                                              ImportTracker importTracker) {
        var factoryParams = analyzeConfigRecordFactory(dep, importTracker);

        if (factoryParams.isEmpty()) {
            return "Result.success(new " + configTypeName + "())";
        }

        var factoryMethod = lowercaseFirst(dep.interfaceSimpleName());
        var accessExprs = new ArrayList<String>();
        var leafNames = new ArrayList<String>();

        for (int i = 0; i < factoryParams.size(); i++) {
            var param = factoryParams.get(i);
            var tomlKey = camelToSnakeCase(param.name());

            accessExprs.add(param.configAccessExpression("config", configSection, tomlKey));
            leafNames.add("c" + (i + 1));
        }

        if (accessExprs.size() > BatchedAll.MAX_FLAT_ARITY) {
            return BatchedAll.renderConfigExpression("Result", accessExprs, leafNames, configTypeName, factoryMethod, "");
        }

        var sb = new StringBuilder();

        sb.append("Result.all(\n");
        for (int i = 0; i < accessExprs.size(); i++) {
            var comma = (i < accessExprs.size() - 1)
                        ? ","
                        : "";

            sb.append("                ").append(accessExprs.get(i)).append(comma).append("\n");
        }

        sb.append("            ).flatMap(").append(configTypeName).append("::").append(factoryMethod).append(")");

        return sb.toString();
    }

    private Option<DependencyModel> findConfigDependencyForType(SliceModel model, String paramType) {
        return Option.from(model.dependencies()
                                .stream()
                                .filter(DependencyModel::isConfigurationSection)
                                .filter(dep -> dep.interfaceQualifiedName()
                                                  .equals(paramType))
                                .findFirst());
    }

    /// Tracks imports during two-phase code generation.
    /// Resolves qualified names to simple names where possible, falling back to FQCN on collisions.
    private static final class ImportTracker {
        private final String currentPackage;
        private final Map<String, String> simpleToQualified = new LinkedHashMap<>();
        private final Set<String> conflicts = new LinkedHashSet<>();

        ImportTracker(String currentPackage) {
            this.currentPackage = currentPackage;
        }

        String use(String qualifiedName) {
            if (qualifiedName == null || qualifiedName.isEmpty()) {
                return qualifiedName;
            }
            // Handle generic types — only import the raw type
            var genericIdx = qualifiedName.indexOf('<');

            if (genericIdx > 0) {
                var rawType = qualifiedName.substring(0, genericIdx);
                var rest = qualifiedName.substring(genericIdx);

                return use(rawType) + rest;
            }
            // Handle array types
            if (qualifiedName.endsWith("[]")) {
                return use(qualifiedName.substring(0, qualifiedName.length() - 2)) + "[]";
            }
            // Primitives and no-package types
            if (!qualifiedName.contains(".")) {
                return qualifiedName;
            }

            var simpleName = extractSimpleName(qualifiedName);

            if (isJavaLang(qualifiedName)) {
                return simpleName;
            }

            if (isInCurrentPackage(qualifiedName)) {
                return simpleName;
            }

            var existing = simpleToQualified.get(simpleName);

            if (existing == null) {
                simpleToQualified.put(simpleName, qualifiedName);

                return simpleName;
            }

            if (existing.equals(qualifiedName)) {
                return simpleName;
            }

            conflicts.add(qualifiedName);

            return qualifiedName;
        }

        List<String> imports() {
            return simpleToQualified.values()
                                    .stream()
                                    .filter(q -> !isInCurrentPackage(q) && !isJavaLang(q))
                                    .sorted()
                                    .toList();
        }

        private String extractSimpleName(String qualifiedName) {
            var lastDot = qualifiedName.lastIndexOf('.');

            return lastDot >= 0
                   ? qualifiedName.substring(lastDot + 1)
                   : qualifiedName;
        }

        private boolean isInCurrentPackage(String qualifiedName) {
            if (!qualifiedName.startsWith(currentPackage + ".")) {
                return false;
            }

            var remainder = qualifiedName.substring(currentPackage.length() + 1);

            return ! remainder.contains(".");
        }

        private boolean isJavaLang(String qualifiedName) {
            if (!qualifiedName.startsWith("java.lang.")) {
                return false;
            }

            var remainder = qualifiedName.substring("java.lang.".length());

            return ! remainder.contains(".");
        }
    }
}
