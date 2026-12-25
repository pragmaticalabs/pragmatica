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
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.pragmatica.jbct.slice.BuildInfo;
import org.pragmatica.jbct.slice.generator.source.Code;
import org.pragmatica.jbct.slice.generator.source.ImportTracker;
import org.pragmatica.jbct.slice.generator.source.SourceWriter;
import org.pragmatica.jbct.slice.generator.source.TypeRef;
import org.pragmatica.jbct.slice.model.DependencyModel;
import org.pragmatica.jbct.slice.model.MethodModel;
import org.pragmatica.jbct.slice.model.MethodModel.MethodParameterInfo;
import org.pragmatica.jbct.slice.model.ResolvedTopicConstant;
import org.pragmatica.jbct.slice.model.SliceModel;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.utils.Causes;

import static org.pragmatica.jbct.slice.generator.NamingHelpers.lowercaseFirst;
import static org.pragmatica.jbct.slice.generator.NamingHelpers.capitalize;
import static org.pragmatica.jbct.slice.generator.SliceAdapterGenerator.effectiveParamType;
import static org.pragmatica.jbct.slice.generator.InterceptorGenerator.collectUniqueInterceptors;
import static org.pragmatica.jbct.slice.generator.InterceptorGenerator.generateNonDirectAsyncFactoryCall;
import static org.pragmatica.jbct.slice.generator.InterceptorGenerator.generateInterceptorWrapping;
import static org.pragmatica.jbct.slice.generator.InterceptorGenerator.generateInterceptorProvideCall;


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

    /// Continuation lines of the wrapper record header: components after the first align under the first, and
    /// `implements` sits under the record name. Both are literal text, as a [Code] keeps its continuation lines verbatim.
    private static final String COMPONENT_CONTINUATION = ",\n                                  ";
    private static final String IMPLEMENTS_CONTINUATION = "\n               implements ";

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

    /// Every resource the generated factory provisions for `model`: slice factory parameters, plain-interface step
    /// factory parameters and method interceptors, found by the same analyses the factory is generated from. One entry
    /// per provision, so a section used twice appears twice.
    public List<DependencyModel> provisionedResources(SliceModel model) {
        var direct = model.dependencies().stream().filter(DependencyModel::isResource);
        var steps = model.dependencies()
                         .stream()
                         .filter(DependencyModel::isPlainInterface)
                         .flatMap(dep -> resources.analyzePlainInterfaceResourceParams(dep)
                                                  .stream())
                         .map(param -> DependencyModel.provisionedResource(param.varName(),
                                                                           param.declaredType(),
                                                                           param.qualifier()));
        var interceptors = collectUniqueInterceptors(model).stream()
                                                    .map(entry -> DependencyModel.provisionedResource(entry.varName(),
                                                                                                      entry.qualifier()
                                                                                                           .resourceType(),
                                                                                                      entry.qualifier()));

        return Stream.of(direct, steps, interceptors)
                     .flatMap(Function.identity())
                     .toList();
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
        // Phase 1: Generate body into buffer, collecting imports. The one writer of the body is created here.
        var bodyBuffer = new StringWriter();
        var bodyOut = new PrintWriter(bodyBuffer);
        var writer = SourceWriter.sourceWriter(bodyOut, importTracker, 0);
        // Register standard imports
        registerImports(writer, "org.pragmatica.lang.Promise", "org.pragmatica.lang.Unit");
        if (terraTarget()) {
            registerImports(writer, "org.pragmatica.terra.TerraContext");
        } else {
            registerImports(writer,
                            "org.pragmatica.aether.slice.MethodHandle",
                            "org.pragmatica.aether.slice.MethodName",
                            "org.pragmatica.aether.slice.Slice",
                            "org.pragmatica.aether.slice.SliceCreationContext",
                            "org.pragmatica.aether.slice.SliceMethod",
                            "org.pragmatica.lang.type.TypeToken",
                            "org.pragmatica.aether.slice.ResourceProviderFacade",
                            "org.pragmatica.serialization.SliceCodec");
        }

        if (model.hasMethodInterceptors() || model.dependencies()
                                                  .stream()
                                                  .anyMatch(dep -> dep.isPublisher() || dep.isStreamResource())) {
            registerImports(writer,
                            "org.pragmatica.lang.type.TypeToken",
                            "org.pragmatica.aether.slice.ProvisioningContext",
                            "org.pragmatica.lang.Functions.Fn1");
        }

        if (!publisherBindings.isEmpty()) {
            registerImports(writer, "org.pragmatica.aether.slice.topic.TypedPublisher");
        }

        if (hasMultiParamMethods(model)) {
            registerImports(writer, "org.pragmatica.lang.Functions.Fn1");
        }

        registerImports(writer, "java.util.List");
        if (jsonSettings) {
            registerImports(writer,
                            "org.pragmatica.aether.slice.JsonCodecSettings",
                            "org.pragmatica.aether.slice.ConfigFacade");
        }

        if (allDeps.stream().anyMatch(DependencyModel::isConfigurationSection) || model.hasConfigUpdateSubscriptions()) {
            registerImports(writer, "org.pragmatica.aether.slice.ConfigFacade", "org.pragmatica.lang.Result");
        }

        if (model.hasConfigUpdateSubscriptions()) {
            registerImports(writer, "org.slf4j.Logger", "org.slf4j.LoggerFactory");
        }
        // Register dependency imports
        for (var dep : allDeps) {
            if (!dep.interfacePackage().equals(basePackage)) {
                registerImports(writer, dep.importName());
            }
        }
        // Class declaration
        writer.line("/**");
        writer.line(" * Factory for $L slice.", sliceName);
        writer.line(" * Generated by slice-processor $L from @Slice $L - do not edit manually.",
                    BuildInfo.VERSION,
                    model.qualifiedName());
        writer.line(" * A compile error in this file originates from the shape of that slice; fix the slice, not this file.");
        writer.line(" */");
        writer.line("public final class $L {", factoryName);
        writer.indent();
        writer.line("private $L() {}", factoryName);
        writer.blank();
        // Request records for multi-param methods (public inner records of factory class)
        generateRequestRecords(writer, model);
        generateProxyRequestRecords(writer, proxyMethodsCache);
        // create() method
        generateCreateMethod(writer, model, allDeps, proxyMethodsCache, publisherBindings);
        writer.blank();
        // createSlice() method
        if (!terraTarget()) {
            adapter.generateCreateSliceMethod(writer, model, proxyMethodsCache, jsonSettings);
        }
        // notifyConfigUpdate() method (only if config update methods or JSON codec settings exist)
        if (model.hasConfigUpdateSubscriptions() || jsonSettings) {
            writer.blank();
            configUpdates.generateNotifyConfigUpdateMethod(writer, model, jsonSettings);
        }

        writer.outdent();
        writer.line("}");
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

    /// Registers each of `qualifiedNames` with the writer's tracker, in order, without writing anything.
    private static void registerImports(SourceWriter writer, String... qualifiedNames) {
        for (var qualifiedName : qualifiedNames) {
            writer.register(TypeRef.of(qualifiedName));
        }
    }

    private boolean hasMultiParamMethods(SliceModel model) {
        return model.methods()
                    .stream()
                    .anyMatch(MethodModel::hasMultipleParams);
    }

    private void generateRequestRecords(SourceWriter writer, SliceModel model) {
        for (var method : model.methods()) {
            if (method.hasMultipleParams()) {
                generateRequestRecord(writer, method);
                writer.blank();
            }

            if (hasWireRequestRecord(method)) {
                generateWireRequestRecord(writer, method);
                writer.blank();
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

    private void generateWireRequestRecord(SourceWriter writer, MethodModel method) {
        writer.line("public record $L($C) {}", wireRequestRecordName(method), parameterList(method.wireParameters()));
    }

    /// The records a dependency proxy encodes a multi-parameter payload as. They are factory-level, not local to the
    /// proxy, because the slice's codec must name them: each is registered under the tag of the record the callee's
    /// factory decodes that payload as ([ProxyMethodInfo#receiverRecordName]), with the same components in the same
    /// order, so the bytes the caller writes are the bytes the callee reads (#2157 A6-1).
    private void generateProxyRequestRecords(SourceWriter writer,
                                             Map<String, List<ProxyMethodInfo>> proxyMethodsCache) {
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

    private void generateRequestRecord(SourceWriter writer, MethodModel method) {
        writer.line("public record $L($C) {}", capitalize(method.name()) + "Request", parameterList(method.parameters()));
    }

    /// `Type name, Type name, ...` for `parameters`, each type through the tracker in order.
    private static Code parameterList(List<MethodParameterInfo> parameters) {
        return Code.join(parameters.stream().map(p -> Code.of("$T $L",
                                                              TypeRef.of(p.type()),
                                                              p.name())).toList(),
                         ", ");
    }

    private void generateCreateMethod(SourceWriter writer,
                                      SliceModel model,
                                      List<DependencyModel> allDeps,
                                      Map<String, List<ProxyMethodInfo>> proxyMethodsCache,
                                      Map<String, ResolvedTopicConstant> publisherBindings) {
        var sliceName = model.simpleName();
        var methodName = lowercaseFirst(sliceName);
        // Split dependencies: resource deps, slice deps (get proxy records), plain interface deps
        var resourceDeps = allDeps.stream().filter(DependencyModel::isResource).toList();
        var sliceDeps = allDeps.stream().filter(DependencyModel::isSliceDependency).toList();
        var plainDeps = allDeps.stream().filter(DependencyModel::isPlainInterface).toList();

        writer.line("public static Promise<$L> $L($L ctx) {",
                    sliceName,
                    methodName,
                    terraTarget()
                    ? "TerraContext"
                    : "SliceCreationContext");
        writer.indent();
        // Generate local proxy records ONLY for slice dependencies
        for (var dep : terraTarget()
                       ? List.<DependencyModel> of()
                       : sliceDeps) {
            proxies.generateLocalProxyRecord(writer, dep, proxyMethodsCache);
            writer.blank();
        }
        // Generate wrapper record if method interceptors are present
        if (model.hasMethodInterceptors()) {
            generateWrapperRecord(writer, model);
            writer.blank();
        }
        // Build the creation chain
        generateCreationChain(writer, model, resourceDeps, sliceDeps, plainDeps, proxyMethodsCache, publisherBindings);
        writer.outdent();
        writer.line("}");
    }

    private void generateWrapperRecord(SourceWriter writer, SliceModel model) {
        var sliceName = model.simpleName();
        var wrapperName = sliceName + "Wrapper";
        // One Fn1 component per method
        var components = model.methods()
                              .stream()
                              .map(method -> Code.of("Fn1<Promise<$T>, $C> $L",
                                                     TypeRef.of(method.responseType()),
                                                     effectiveParamType(method),
                                                     method.name() + "Fn"))
                              .toList();

        writer.line("record $L($C)$L$L {",
                    wrapperName,
                    Code.join(components, COMPONENT_CONTINUATION),
                    IMPLEMENTS_CONTINUATION,
                    sliceName);
        writer.indent();
        // Generate method implementations
        //
        // These branch on the PAYLOAD view, and a context-carrying subscriber (#386 D5) never
        // reaches here: the processor refuses MessageContext combined with method interceptors, and
        // this record is only generated when the slice has interceptors. That refusal is load-bearing,
        // not incidental. Do not "fix" this branching to accept the 2-arg shape — every Fn1 component
        // above is typed on the payload alone, so the only way to make it compile is to drop the
        // context on the floor, which is precisely the lie D5 exists to prevent.
        for (var method : model.methods()) {
            writer.blank();
            writer.line("@Override");
            writer.line(wrapperSignature(method));
            writer.indent();
            writer.line(wrapperDelegation(method));
            writer.outdent();
            writer.line("}");
        }

        writer.outdent();
        writer.line("}");
    }

    private static Code wrapperSignature(MethodModel method) {
        var responseType = TypeRef.of(method.responseType());

        return method.hasNoParams()
               ? Code.of("public Promise<$T> $L() {", responseType, method.name())
               : method.hasSingleParam()
                 ? Code.of("public Promise<$T> $L($T $L) {",
                           responseType,
                           method.name(),
                           TypeRef.of(method.parameters().getFirst().type()),
                           method.parameters().getFirst().name())
                 : Code.of("public Promise<$T> $L($C) {",
                           responseType,
                           method.name(),
                           parameterList(method.parameters()));
    }

    private static Code wrapperDelegation(MethodModel method) {
        var component = method.name() + "Fn";

        return method.hasNoParams()
               ? Code.of("return $L.apply(Unit.unit());",
                         component)
               : method.hasSingleParam()
                 ? Code.of("return $L.apply($L);",
                           component,
                           method.parameters().getFirst().name())
                 : Code.of("return $L.apply(new $L($L));",
                           component,
                           capitalize(method.name()) + "Request",
                           method.parameters().stream().map(MethodParameterInfo::name).collect(Collectors.joining(", ")));
    }

    private void generateCreationChain(SourceWriter writer,
                                       SliceModel model,
                                       List<DependencyModel> resourceDeps,
                                       List<DependencyModel> sliceDeps,
                                       List<DependencyModel> plainDeps,
                                       Map<String, List<ProxyMethodInfo>> proxyMethodsCache,
                                       Map<String, ResolvedTopicConstant> publisherBindings) {
        var sliceName = model.simpleName();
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
                                         writer.render(Code.of("ctx.slice($T.class)",
                                                               TypeRef.of(dep.interfaceQualifiedName())))));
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
                                             writer.render(Code.of("ctx.resources().provide($T.class, $S)",
                                                                   TypeRef.of(param.qualifiedResourceTypeName()),
                                                                   param.qualifier().configSection()))));
                }
            }
        }

        if (entries.isEmpty()) {
            // No async deps — plain deps are constructed synchronously
            generateSyncOnlyBody(writer, model, sliceName, plainDeps, plainInterfaceParams);

            return;
        }

        var varNames = entries.stream().map(AllEntry::varName).toList();
        var isNonDirect = model.factoryReturnKind() != SliceModel.FactoryReturnKind.DIRECT;
        var chainMethod = isNonDirect
                          ? "flatMap"
                          : "map";

        if (entries.size() <= BatchedAll.MAX_FLAT_ARITY) {
            // Flat Promise.all(...) — unchanged for slices within the core arity-15 ceiling.
            writer.line("return Promise.all(");
            writer.indent();
            for (int i = 0; i < entries.size(); i++) {
                var entry = entries.get(i);
                var comma = (i < entries.size() - 1)
                            ? ","
                            : "";

                writer.line("$L$L", entry.promiseExpression(), comma);
            }

            writer.outdent();
            writer.line(")");
            writer.line(".$L(($L) -> {",
                        chainMethod,
                        String.join(", ", varNames));
            writer.indent();
            generateCreationBody(writer,
                                 model,
                                 sliceDeps,
                                 plainDeps,
                                 plainInterfaceParams,
                                 proxyMethodsCache,
                                 interceptorEntries);
            writer.outdent();
            writer.line("});");
        } else {
            // More than 15 asynchronously provisioned dependencies: batch them into <=15-wide Tuple
            // parts (materialized with .id()) that all launch before the outer join, then cascade
            // Tuple.map to rebind every value for the factory. This lifts the former hard limit while
            // preserving Promise.all's concurrency and collect-all-failures semantics.
            var partExprs = entries.stream().map(AllEntry::promiseExpression).toList();
            var openParens = new AtomicInteger();
            // TRANSITIONAL (#3931): BatchedAll writes text lines at absolute indentation (it takes and answers
            // expression text, like AllEntry), so it keeps a PrintWriter until the next lane converts it.
            writer.withPrintWriter(0,
                                   (out, indentation) -> openParens.set(BatchedAll.openBatchedPromiseBody(out,
                                                                                                          partExprs,
                                                                                                          varNames,
                                                                                                          chainMethod)));
            writer.indent();
            generateCreationBody(writer,
                                 model,
                                 sliceDeps,
                                 plainDeps,
                                 plainInterfaceParams,
                                 proxyMethodsCache,
                                 interceptorEntries);
            writer.outdent();
            writer.withPrintWriter(0,
                                   (out, indentation) -> BatchedAll.closeBatchedPromiseBody(out, openParens.get()));
        }
    }

    /// Emits the creation-chain body — proxy-record instantiation, plain-interface construction and
    /// the factory call/wrap — that runs inside the innermost `Promise.all(...).<chain>((...) -> {`
    /// lambda. Shared by the flat and the batched (&gt;15 dependency) assembly shapes.
    private void generateCreationBody(SourceWriter writer,
                                      SliceModel model,
                                      List<DependencyModel> sliceDeps,
                                      List<DependencyModel> plainDeps,
                                      Map<String, List<PlainInterfaceFactoryParam>> plainInterfaceParams,
                                      Map<String, List<ProxyMethodInfo>> proxyMethodsCache,
                                      List<InterceptorEntry> interceptorEntries) {
        var sliceName = model.simpleName();
        var isNonDirect = model.factoryReturnKind() != SliceModel.FactoryReturnKind.DIRECT;
        // Terra injects the fully intercepted dependency once; Aether builds invocation proxies.
        for (var dep : terraTarget()
                       ? List.<DependencyModel> of()
                       : sliceDeps) {
            var methods = proxyMethodsCache.get(dep.interfaceQualifiedName());
            var handleArgs = methods.stream().map(m -> dep.parameterName() + "_" + m.name()).toList();

            writer.line("var $L = new $L($L);",
                        dep.parameterName(),
                        dep.localRecordName(),
                        String.join(", ", handleArgs));
        }
        // Construct plain interface deps
        for (var dep : plainDeps) {
            generatePlainDependency(writer, dep, plainInterfaceParams);
        }
        // Call factory and wrap
        var factoryArgs = model.dependencies().stream().map(DependencyModel::parameterName).toList();
        var factoryCall = sliceName + "." + model.factoryMethodName() + "(" + String.join(", ", factoryArgs) + ")";

        if (isNonDirect) {
            generateNonDirectAsyncFactoryCall(writer, model, factoryCall, interceptorEntries);
        } else if (model.hasMethodInterceptors()) {
            writer.line("var impl = $L;", factoryCall);
            writer.blank();
            generateInterceptorWrapping(writer, model, interceptorEntries);
        } else {
            writer.line("return $L;", factoryCall);
        }
    }

    /// One plain-interface dependency, constructed by its factory method from the resources provisioned for it.
    private void generatePlainDependency(SourceWriter writer,
                                         DependencyModel dep,
                                         Map<String, List<PlainInterfaceFactoryParam>> plainInterfaceParams) {
        var factoryMethodName = lowercaseFirst(dep.interfaceSimpleName());
        var params = plainInterfaceParams.getOrDefault(dep.parameterName(), List.of());
        var argList = params.stream().map(PlainInterfaceFactoryParam::varName).collect(Collectors.joining(", "));
        var stepCall = dep.sourceUsableName() + "." + factoryMethodName + "(" + argList + ")";

        writer.line("var $L = $C;",
                    dep.parameterName(),
                    terraTarget()
                    ? Code.of("ctx.retainStep($S, $L)", dep.parameterName(), stepCall)
                    : Code.literal(stepCall));
    }

    /// Generates body when there are no async entries (only plain/no deps).
    private void generateSyncOnlyBody(SourceWriter writer,
                                      SliceModel model,
                                      String sliceName,
                                      List<DependencyModel> plainDeps,
                                      Map<String, List<PlainInterfaceFactoryParam>> plainInterfaceParams) {
        // Construct plain interface deps synchronously
        for (var dep : plainDeps) {
            generatePlainDependency(writer, dep, plainInterfaceParams);
        }

        var factoryArgs = buildFactoryArgs(model, plainDeps);
        var factoryCall = sliceName + "." + model.factoryMethodName() + "(" + String.join(", ", factoryArgs) + ")";

        switch (model.factoryReturnKind()) {
            case DIRECT -> {
                writer.line("var instance = $L;", factoryCall);
                writer.line("return Promise.success(instance);");
            }
            case RESULT -> writer.line("return $L.async();", factoryCall);
            case OPTION -> writer.line("return $L.toResult().async();",
                                       factoryCall);
            case PROMISE -> writer.line("return $L;", factoryCall);
        }
    }

    private List<String> buildFactoryArgs(SliceModel model, List<DependencyModel> plainDeps) {
        return model.dependencies()
                    .stream()
                    .map(DependencyModel::parameterName)
                    .toList();
    }
}
