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
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import org.pragmatica.jbct.slice.BuildInfo;
import org.pragmatica.jbct.slice.generator.source.Code;
import org.pragmatica.jbct.slice.generator.source.ImportTracker;
import org.pragmatica.jbct.slice.generator.source.SourceWriter;
import org.pragmatica.jbct.slice.model.DependencyModel;
import org.pragmatica.jbct.slice.model.MethodModel;
import org.pragmatica.jbct.slice.model.MethodModel.MethodParameterInfo;
import org.pragmatica.jbct.slice.model.ResolvedTopicConstant;
import org.pragmatica.jbct.slice.model.SliceModel;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.utils.Causes;

import static org.pragmatica.jbct.slice.generator.NamingHelpers.escapeJavaString;
import static org.pragmatica.jbct.slice.generator.NamingHelpers.lowercaseFirst;
import static org.pragmatica.jbct.slice.generator.NamingHelpers.capitalize;
import static org.pragmatica.jbct.slice.generator.SliceAdapterGenerator.effectiveParamType;
import static org.pragmatica.jbct.slice.generator.InterceptorGenerator.collectUniqueInterceptors;
import static org.pragmatica.jbct.slice.generator.InterceptorGenerator.generateNonDirectAsyncFactoryCall;
import static org.pragmatica.jbct.slice.generator.InterceptorGenerator.generateInterceptorWrapping;
import static org.pragmatica.jbct.slice.generator.InterceptorGenerator.generateInterceptorProvideCall;
import static org.pragmatica.jbct.slice.generator.InterceptorGenerator.generateNoDepInterceptorBody;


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
    private boolean terraTarget() {
        return context.terraTarget();
    }

    private final Filer filer;
    private final DependencyVersionResolver versionResolver;
    private final GeneratorContext context;
    private final DependencyProxyGenerator proxies;
    private final ResourceProvisioningGenerator resources;
    private final CodecOverrideGenerator codecs;
    private final SliceAdapterGenerator adapter;
    private final ConfigUpdateGenerator configUpdates;

    public FactoryClassGenerator(ProcessingEnvironment processingEnv,
                                 Filer filer,
                                 Elements elements,
                                 Types types,
                                 DependencyVersionResolver versionResolver) {
        this.filer = filer;
        this.versionResolver = versionResolver;
        this.context = GeneratorContext.generatorContext(processingEnv, elements, types);
        this.proxies = new DependencyProxyGenerator(context);
        this.resources = new ResourceProvisioningGenerator(context);
        this.codecs = new CodecOverrideGenerator(context);
        this.adapter = new SliceAdapterGenerator(context, resources, codecs);
        this.configUpdates = new ConfigUpdateGenerator(resources);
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
            adapter.generateCreateSliceMethod(classBodyWriter(bodyOut, importTracker),
                                              model,
                                              proxyMethodsCache,
                                              jsonSettings);
        }
        // notifyConfigUpdate() method (only if config update methods or JSON codec settings exist)
        if (model.hasConfigUpdateSubscriptions() || jsonSettings) {
            bodyOut.println();
            configUpdates.generateNotifyConfigUpdateMethod(classBodyWriter(bodyOut, importTracker), model, jsonSettings);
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

    /// TRANSITIONAL adapter (#3931): the shared `PrintWriter` and tracker seen as a [SourceWriter] positioned inside the
    /// factory class body, for emitters already converted while their callers still hold a `PrintWriter`.
    private static SourceWriter classBodyWriter(PrintWriter out, ImportTracker importTracker) {
        return SourceWriter.sourceWriter(out, importTracker, 1);
    }

    /// TRANSITIONAL adapter (#3931): as [#classBodyWriter], positioned inside the factory's `create` method body.
    private static SourceWriter createBodyWriter(PrintWriter out, ImportTracker importTracker) {
        return SourceWriter.sourceWriter(out, importTracker, 2);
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
        var writer = classBodyWriter(out, importTracker);

        for (var methods : proxyMethodsCache.values()) {
            for (var method : methods) {
                if (method.hasPayloadRecord()) {
                    var reqComponents = method.wireParams()
                                              .stream()
                                              .map(p -> Code.of("$T $L",
                                                                p.type(),
                                                                p.name()))
                                              .toList();

                    writer.line("record $L($C) {}", method.requestRecordName(), Code.join(reqComponents, ", "));
                    writer.blank();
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
            proxies.generateLocalProxyRecord(createBodyWriter(out, importTracker), dep, proxyMethodsCache);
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
        // TRANSITIONAL (#3931): the components are joined as text for the unconverted record header below.
        var writer = SourceWriter.sourceWriter(out, importTracker, 0);

        for (var method : model.methods()) {
            var responseType = importTracker.use(method.responseType().toString());
            var paramType = writer.render(effectiveParamType(method));

            components.add("Fn1<Promise<" + responseType + ">, " + paramType + "> " + method.name() + "Fn");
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

    private void generateCreationChain(PrintWriter out,
                                       SliceModel model,
                                       List<DependencyModel> resourceDeps,
                                       List<DependencyModel> sliceDeps,
                                       List<DependencyModel> plainDeps,
                                       Map<String, List<ProxyMethodInfo>> proxyMethodsCache,
                                       ImportTracker importTracker,
                                       Map<String, ResolvedTopicConstant> publisherBindings) {
        var sliceName = model.simpleName();
        var writer = classBodyWriter(out, importTracker);
        var entries = new ArrayList<AllEntry>();
        // Resource deps
        for (var resource : resourceDeps) {
            entries.add(new AllEntry(resource.parameterName(),
                                     writer.render(resources.generateResourceProvideCall(writer,
                                                                                         resource,
                                                                                         publisherBindings))));
        }
        // Interceptor deps (deduplicated)
        var interceptorEntries = collectUniqueInterceptors(model);

        for (var ie : interceptorEntries) {
            entries.add(new AllEntry(ie.varName(), writer.render(generateInterceptorProvideCall(ie))));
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

                entries.add(new AllEntry(handle.varName(),
                                         writer.render(proxies.generateMethodHandleCall(handle))));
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
            // TRANSITIONAL (#3931): the interceptor emitter writes through a writer over the shared `out`, 3 levels in.
            generateNonDirectAsyncFactoryCall(SourceWriter.sourceWriter(out, importTracker, 3),
                                              model,
                                              factoryCall,
                                              interceptorEntries);
        } else if (model.hasMethodInterceptors()) {
            out.println("            var impl = " + factoryCall + ";");
            out.println();
            // TRANSITIONAL (#3931): as above, 3 levels in.
            generateInterceptorWrapping(SourceWriter.sourceWriter(out, importTracker, 3), model, interceptorEntries);
        } else {
            out.println("            return " + factoryCall + ";");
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
            // TRANSITIONAL (#3931): as above, 2 levels in.
            generateNoDepInterceptorBody(SourceWriter.sourceWriter(out, importTracker, 2), model, sliceName);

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

    private List<String> buildFactoryArgs(SliceModel model, List<DependencyModel> plainDeps) {
        return model.dependencies()
                    .stream()
                    .map(DependencyModel::parameterName)
                    .toList();
    }
}
