// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.jbct.slice.generator;

import javax.annotation.processing.Filer;
import javax.annotation.processing.ProcessingEnvironment;
import javax.lang.model.util.Elements;
import javax.lang.model.util.Types;
import javax.tools.JavaFileObject;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import org.pragmatica.jbct.slice.BuildInfo;
import org.pragmatica.jbct.slice.model.DependencyModel;
import org.pragmatica.jbct.slice.model.KeyExtractorInfo;
import org.pragmatica.jbct.slice.model.MethodModel;
import org.pragmatica.jbct.slice.model.MethodModel.MethodParameterInfo;
import org.pragmatica.jbct.slice.model.PlainInterfaceModel;
import org.pragmatica.jbct.slice.model.ResolvedTopicConstant;
import org.pragmatica.jbct.slice.model.ResourceQualifierModel;
import org.pragmatica.jbct.slice.model.SliceModel;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.utils.Causes;

import static org.pragmatica.jbct.slice.generator.NamingHelpers.escapeJavaString;
import static org.pragmatica.jbct.slice.generator.NamingHelpers.lowercaseFirst;
import static org.pragmatica.jbct.slice.generator.NamingHelpers.capitalize;
import static org.pragmatica.jbct.slice.generator.NamingHelpers.camelToSnakeCase;
import static org.pragmatica.jbct.slice.generator.NamingHelpers.computeSliceArtifactCoordinate;
import static org.pragmatica.jbct.slice.generator.DependencyProxyGenerator.CALLER_REQUEST_TYPE;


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

    private boolean terraTarget() {
        return "terra".equals(processingEnv.getOptions().get("slice.target"));
    }

    private final ProcessingEnvironment processingEnv;
    private final Filer filer;
    private final Elements elements;
    private final Types types;
    private final DependencyVersionResolver versionResolver;
    private final GeneratorContext context;
    private final DependencyProxyGenerator proxies;
    private final ResourceProvisioningGenerator resources;
    private final CodecOverrideGenerator codecs;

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
        this.context = GeneratorContext.generatorContext(processingEnv, elements, types);
        this.proxies = new DependencyProxyGenerator(context);
        this.resources = new ResourceProvisioningGenerator(context);
        this.codecs = new CodecOverrideGenerator(context);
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
                proxyMethodsCache.put(dep.interfaceQualifiedName(), proxies.collectProxyMethods(dep));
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
    static boolean hasWireRequestRecord(MethodModel method) {
        return method.takesCaller() && method.wireParameters()
                                             .size() > 1;
    }

    static String wireRequestRecordName(MethodModel method) {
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
            proxies.generateLocalProxyRecord(out, dep, proxyMethodsCache, importTracker);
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
                                     resources.generateResourceProvideCall(resource, importTracker, publisherBindings)));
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
            var params = resources.analyzePlainInterfaceResourceParams(dep);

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
            var handleArgs = methods.stream().map(m -> dep.parameterName() + "_" + m.name()).toList();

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
            return dep.parameterName() + "_" + method.name();
        }
    }

    private String generateMethodHandleCall(HandleInfo handle, ImportTracker importTracker) {
        var artifact = escapeJavaString(handle.dep.fullArtifact().or(() -> "UNRESOLVED"));
        var methodName = escapeJavaString(handle.method.name());
        var requestType = resolveProxyRequestType(handle, importTracker);
        var responseType = importTracker.use(handle.method.responseType());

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
            return importTracker.use(handle.method.params().getFirst().type());
        }

        return handle.method.requestRecordName();
    }

    private void generateCreateSliceMethod(PrintWriter out,
                                           SliceModel model,
                                           Map<String, List<ProxyMethodInfo>> proxyMethodsCache,
                                           ImportTracker importTracker,
                                           boolean jsonSettings) {
        var sliceName = model.simpleName();
        var methodName = lowercaseFirst(sliceName);
        var sliceRecordName = methodName + "Slice";
        var sliceArtifactCoordinate = computeSliceArtifactCoordinate(processingEnv, sliceName);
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
        codecs.generateCodecOverride(out, model, proxyMethodsCache, importTracker);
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
                    var params = resources.analyzePlainInterfaceResourceParams(stepDep);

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
        var factoryParams = resources.analyzeConfigRecordFactory(dep, importTracker);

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
}
