// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.jbct.slice.generator;

import javax.annotation.processing.ProcessingEnvironment;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import org.pragmatica.jbct.slice.generator.source.Code;
import org.pragmatica.jbct.slice.generator.source.SourceWriter;
import org.pragmatica.jbct.slice.generator.source.TypeRef;
import org.pragmatica.jbct.slice.model.DependencyModel;
import org.pragmatica.jbct.slice.model.MethodModel;
import org.pragmatica.jbct.slice.model.MethodModel.MethodParameterInfo;
import org.pragmatica.jbct.slice.model.PlainInterfaceModel;
import org.pragmatica.jbct.slice.model.SliceModel;

import static org.pragmatica.jbct.slice.generator.NamingHelpers.lowercaseFirst;
import static org.pragmatica.jbct.slice.generator.NamingHelpers.capitalize;
import static org.pragmatica.jbct.slice.generator.NamingHelpers.computeSliceArtifactCoordinate;
import static org.pragmatica.jbct.slice.generator.DependencyProxyGenerator.CALLER_REQUEST_TYPE;
import static org.pragmatica.jbct.slice.generator.FactoryClassGenerator.hasWireRequestRecord;
import static org.pragmatica.jbct.slice.generator.FactoryClassGenerator.wireRequestRecordName;


/// Generates the `createSlice(...)` method of the slice factory: the `Slice` adapter that exposes the slice methods to
/// the Aether runtime, with its transitive plain-interface steps and resources.
final class SliceAdapterGenerator {
    /// Carrier the runtime hands a context-carrying subscriber (#386 D5): the adapter accepts it,
    /// unpacks it, and invokes the user method with `(T event, MessageContext context)`.
    private static final TypeRef CONTEXTUAL_EVENT_TYPE = TypeRef.of("org.pragmatica.aether.slice.topic.ContextualEvent");

    /// The carrier the bridge hands a caller-taking method (#2157).
    private static final TypeRef CALLER_REQUEST = TypeRef.of(CALLER_REQUEST_TYPE);
    /// The security context handed to a `SecurityContext` or `Principal` parameter of a caller-taking method.
    private static final TypeRef SECURITY_CONTEXT = TypeRef.of(MethodModel.SECURITY_CONTEXT_TYPE);
    /// The implicit provision of a routed slice's JSON codec settings (#2378); `resources.toml` `[json]`, live.
    private static final String JSON_SETTINGS_PROVIDE = "ctx.resources().provide(JsonCodecSettings.class, \"json\")";

    private final ProcessingEnvironment processingEnv;
    private final ResourceProvisioningGenerator resources;
    private final CodecOverrideGenerator codecs;

    SliceAdapterGenerator(GeneratorContext context,
                          ResourceProvisioningGenerator resources,
                          CodecOverrideGenerator codecs) {
        this.processingEnv = context.processingEnv();
        this.resources = resources;
        this.codecs = codecs;
    }

    /// Writes the `createSlice` method at the writer's current depth (inside the factory class body).
    void generateCreateSliceMethod(SourceWriter out,
                                   SliceModel model,
                                   Map<String, List<ProxyMethodInfo>> proxyMethodsCache,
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

        out.line("public static Promise<Slice> $L(SliceCreationContext ctx) {", methodName + "Slice");
        out.indent();
        // Generate local adapter record — add step fields when transitive methods exist
        var recordComponents = new ArrayList<Code>();

        recordComponents.add(Code.of("$L delegate", sliceName));
        recordComponents.add(Code.literal("ResourceProviderFacade resources"));
        if (jsonSettings) {
            recordComponents.add(Code.literal("JsonCodecSettings jsonCodecSettings"));
        }

        for (var step : transitiveSteps) {
            var stepDep = findDependencyByParamName(model, step.parameterName());

            if (stepDep != null) {
                recordComponents.add(Code.of("$T $L",
                                             TypeRef.of(stepDep.interfaceQualifiedName()),
                                             step.parameterName()));
            }
        }

        out.line("record $L($C) implements Slice, $L {", sliceRecordName, Code.join(recordComponents, ", "), sliceName);
        out.indent();
        out.line("@Override");
        out.line("public List<SliceMethod<?, ?>> methods() {");
        out.indent();
        out.line("return List.of(");
        out.indent();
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

            generateSliceMethodEntry(out, method, "delegate", null);
            out.line(")$L", comma);
        }
        // Generate SliceMethod entries for transitive methods
        for (var step : transitiveSteps) {
            for (var method : step.annotatedMethods()) {
                entryIndex++;
                var comma = (entryIndex < totalEntries)
                            ? ","
                            : "";

                generateSliceMethodEntry(out, method, step.parameterName(), step.parameterName());
                out.line(")$L", comma);
            }
        }

        out.outdent();
        out.line(");");
        out.outdent();
        out.line("}");
        // Generate stop() override for resource cleanup
        out.blank();
        out.line("@Override");
        out.line("public Promise<Unit> stop() {");
        out.indent();
        out.line("return resources.releaseAll($S);", sliceArtifactCoordinate);
        out.outdent();
        out.line("}");
        // Generate codec() override
        codecs.generateCodecOverride(out, model, proxyMethodsCache);
        if (jsonSettings) {
            out.blank();
            out.line("@Override");
            out.line("public JsonCodecSettings jsonCodecSettings() {");
            out.indent();
            out.line("return jsonCodecSettings;");
            out.outdent();
            out.line("}");
        }
        // Generate delegate methods for the slice interface
        for (var method : methods) {
            out.blank();
            out.line("@Override");
            var responseType = TypeRef.of(method.responseType());
            // These overrides mirror the interface signature, so they branch on the DECLARED
            // parameters rather than the payload view: a context-carrying subscriber declares two
            // parameters and must be overridden with both, or the record fails to implement it.
            var declared = method.parameters();

            if (declared.isEmpty()) {
                out.line("public Promise<$T> $L() {", responseType, method.name());
                out.indent();
                out.line("return delegate.$L();", method.name());
            } else if (declared.size() == 1) {
                var paramType = TypeRef.of(declared.getFirst().type());

                out.line("public Promise<$T> $L($T $L) {",
                         responseType,
                         method.name(),
                         paramType,
                         declared.getFirst().name());
                out.indent();
                out.line("return delegate.$L($L);",
                         method.name(),
                         declared.getFirst().name());
            } else {
                var paramList = Code.join(declared.stream().map(SliceAdapterGenerator::declaredParameter).toList(),
                                          ", ");
                var argList = declared.stream().map(MethodParameterInfo::name).collect(Collectors.joining(", "));

                out.line("public Promise<$T> $L($C) {", responseType, method.name(), paramList);
                out.indent();
                out.line("return delegate.$L($L);", method.name(), argList);
            }

            out.outdent();
            out.line("}");
        }

        out.outdent();
        out.line("}");
        out.blank();
        out.line("var resources = ctx.resources();");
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
                            stepResourceEntries.add(new AllEntry(param.varName(), out.render(resourceProvision(param))));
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
                                             stepResourceParams);
            } else {
                // Need to provision step resources in parallel with create()
                generateTransitiveWithResources(out,
                                                model,
                                                methodName,
                                                sliceRecordName,
                                                transitiveSteps,
                                                stepResourceEntries,
                                                stepResourceParams,
                                                jsonSettings);
            }
        } else if (jsonSettings) {
            out.line("return Promise.all($L(ctx), $L)", methodName, JSON_SETTINGS_PROVIDE);
            out.line("              .map((impl, jsonCodecSettings) -> new $L(impl, resources, jsonCodecSettings));",
                     sliceRecordName);
        } else {
            out.line("return $L(ctx)", methodName);
            out.line("           .map(impl -> new $L(impl, resources));", sliceRecordName);
        }

        out.outdent();
        out.line("}");
    }

    /// A parameter declaration, `Type name`, of the slice interface method being overridden.
    private static Code declaredParameter(MethodParameterInfo parameter) {
        return Code.of("$T $L",
                       TypeRef.of(parameter.type()),
                       parameter.name());
    }

    /// The provision of a plain-interface step's resource: `ctx.resources().provide(Type.class, "section")`.
    private static Code resourceProvision(PlainInterfaceFactoryParam param) {
        return Code.of("ctx.resources().provide($T.class, $S)",
                       TypeRef.of(param.qualifiedResourceTypeName()),
                       param.qualifier().configSection());
    }

    private void generateTransitiveMapClosure(SourceWriter out,
                                              SliceModel model,
                                              String methodName,
                                              String sliceRecordName,
                                              List<PlainInterfaceModel> transitiveSteps,
                                              Map<String, List<PlainInterfaceFactoryParam>> stepResourceParams) {
        out.line("return $L(ctx)", methodName);
        out.indent();
        out.indent();
        out.line("   .map(impl -> {");
        out.indent();
        writeStepConstruction(out, model, transitiveSteps, stepResourceParams, "   ");
        var ctorArgs = "impl, resources";

        for (var step : transitiveSteps) {
            ctorArgs += ", " + step.parameterName();
        }

        out.line("   return new $L($L);", sliceRecordName, ctorArgs);
        out.outdent();
        out.line("   });");
        out.outdent();
        out.outdent();
    }

    private void generateTransitiveWithResources(SourceWriter out,
                                                 SliceModel model,
                                                 String methodName,
                                                 String sliceRecordName,
                                                 List<PlainInterfaceModel> transitiveSteps,
                                                 List<AllEntry> stepResourceEntries,
                                                 Map<String, List<PlainInterfaceFactoryParam>> stepResourceParams,
                                                 boolean jsonSettings) {
        // Use Promise.all to provision step resources in parallel with create()
        // TRANSITIONAL (#3931): the leaves are expression text, as `BatchedAll` and `AllEntry` still take strings.
        var leafExprs = new ArrayList<String>();

        leafExprs.add(methodName + "(ctx)");
        stepResourceEntries.forEach(e -> leafExprs.add(e.promiseExpression()));
        var varNames = new ArrayList<String>();

        varNames.add("impl");
        stepResourceEntries.forEach(e -> varNames.add(e.varName()));
        if (leafExprs.size() <= BatchedAll.MAX_FLAT_ARITY) {
            out.line("return Promise.all(");
            out.indent();
            for (int i = 0; i < leafExprs.size(); i++) {
                var comma = (i < leafExprs.size() - 1)
                            ? ","
                            : "";

                out.line("$L$L", leafExprs.get(i), comma);
            }

            out.outdent();
            out.line(")");
            out.line(".map(($L) -> {",
                     String.join(", ", varNames));
            out.indent();
            generateTransitiveResourceBody(out,
                                           model,
                                           sliceRecordName,
                                           transitiveSteps,
                                           stepResourceParams,
                                           jsonSettings);
            out.outdent();
            out.line("});");
        } else {
            // More than 15 provisioned values (create() + step resources): batch to stay within the
            // core Promise.all ceiling while keeping the parallel provisioning semantics.
            var openParens = openBatchedPromiseBody(out, leafExprs, varNames);

            out.indent();
            generateTransitiveResourceBody(out,
                                           model,
                                           sliceRecordName,
                                           transitiveSteps,
                                           stepResourceParams,
                                           jsonSettings);
            out.outdent();
            closeBatchedPromiseBody(out, openParens);
        }
    }

    /// TRANSITIONAL (#3931): `BatchedAll` writes through a [java.io.PrintWriter] with absolute indentation and is
    /// shared with `FactoryClassGenerator`, which a later lane converts; the text it writes is carried onto the
    /// writer unchanged.
    private static int openBatchedPromiseBody(SourceWriter out, List<String> leafExprs, List<String> varNames) {
        var buffer = new StringWriter();
        var openParens = BatchedAll.openBatchedPromiseBody(new PrintWriter(buffer), leafExprs, varNames, "map");

        out.withPrintWriter(0, (writer, indentation) -> writer.print(buffer));

        return openParens;
    }

    /// TRANSITIONAL (#3931): see [#openBatchedPromiseBody].
    private static void closeBatchedPromiseBody(SourceWriter out, int openParens) {
        out.withPrintWriter(0, (writer, indentation) -> BatchedAll.closeBatchedPromiseBody(writer, openParens));
    }

    private void generateTransitiveResourceBody(SourceWriter out,
                                                SliceModel model,
                                                String sliceRecordName,
                                                List<PlainInterfaceModel> transitiveSteps,
                                                Map<String, List<PlainInterfaceFactoryParam>> stepResourceParams,
                                                boolean jsonSettings) {
        writeStepConstruction(out, model, transitiveSteps, stepResourceParams, "");
        var ctorArgs = jsonSettings
                       ? "impl, resources, jsonCodecSettings"
                       : "impl, resources";

        for (var step : transitiveSteps) {
            ctorArgs += ", " + step.parameterName();
        }

        out.line("return new $L($L);", sliceRecordName, ctorArgs);
    }

    /// One `var step = Interface.factory(resources...);` line per plain-interface step that has a dependency;
    /// `alignment` is the text between the writer's indentation and the statement.
    private void writeStepConstruction(SourceWriter out,
                                       SliceModel model,
                                       List<PlainInterfaceModel> transitiveSteps,
                                       Map<String, List<PlainInterfaceFactoryParam>> stepResourceParams,
                                       String alignment) {
        for (var step : transitiveSteps) {
            var stepDep = findDependencyByParamName(model, step.parameterName());

            if (stepDep != null) {
                var factoryMethodName = lowercaseFirst(stepDep.interfaceSimpleName());
                var params = stepResourceParams.getOrDefault(step.parameterName(), List.of());
                var argList = params.stream()
                                    .map(PlainInterfaceFactoryParam::varName)
                                    .collect(Collectors.joining(", "));

                out.line("$Lvar $L = $T.$L($L);",
                         alignment,
                         step.parameterName(),
                         TypeRef.of(stepDep.interfaceQualifiedName()),
                         factoryMethodName,
                         argList);
            }
        }
    }

    /// Generate a single SliceMethod entry for the methods() list.
    /// When stepPrefix is non-null, the method name is qualified with the step parameter name.
    private void generateSliceMethodEntry(SourceWriter out,
                                          MethodModel method,
                                          String delegateExpr,
                                          String stepPrefix) {
        var qualifiedName = (stepPrefix != null)
                            ? stepPrefix + capitalize(method.name())
                            : method.name();
        var responseType = TypeRef.of(method.responseType());

        out.line("new SliceMethod<>(");
        out.indent();
        out.line("MethodName.methodName($S).expect($S),",
                 qualifiedName,
                 "method name literal: " + qualifiedName);
        if (method.hasMessageContext()) {
            // #386 D5: the dispatcher delivers a ContextualEvent; the adapter unpacks it so the user
            // method keeps its declared (T event, MessageContext context) shape.
            var eventType = TypeRef.of(method.payloadParameters().getFirst().type());
            // The response and carrier types are registered before the event type: that order decides which of two
            // same-named types keeps the simple name, and it is the order the lines have always resolved them in.
            out.register(responseType);
            out.register(CONTEXTUAL_EVENT_TYPE);
            out.line("contextual -> $L.$L(($T) contextual.event(), contextual.context()),",
                     delegateExpr,
                     method.name(),
                     eventType);
            out.line("new TypeToken<$T>() {},", responseType);
            out.line("new TypeToken<$T>() {}", CONTEXTUAL_EVENT_TYPE);
        } else if (method.takesCaller()) {
            // #2157: the bridge delivers a CallerRequest (the decoded payload and the caller's identity); the adapter
            // hands the identity to the security parameters, so the user method keeps its declared shape.
            // Registered before the arguments, as above.
            out.register(responseType);
            out.register(CALLER_REQUEST);
            var argList = Code.join(method.parameters().stream().map(p -> callerArgument(method, p)).toList(),
                                    ", ");

            out.line("__caller -> $L.$L($C),", delegateExpr, method.name(), argList);
            out.line("new TypeToken<$T>() {},", responseType);
            out.line("new TypeToken<$T>() {}", CALLER_REQUEST);
        } else if (method.hasNoParams()) {
            out.line("_unit -> $L.$L(),", delegateExpr, method.name());
            out.line("new TypeToken<$T>() {},", responseType);
            out.line("new TypeToken<Unit>() {}");
        } else if (method.hasSingleParam()) {
            out.line("$L::$L,", delegateExpr, method.name());
            out.line("new TypeToken<$T>() {},", responseType);
            out.line("new TypeToken<$T>() {}",
                     TypeRef.of(method.parameters().getFirst().type()));
        } else {
            var requestRecordName = capitalize(method.name()) + "Request";
            var argList = method.parameters()
                                .stream()
                                .map(p -> "request." + p.name() + "()")
                                .collect(Collectors.joining(", "));

            out.line("request -> $L.$L($L),", delegateExpr, method.name(), argList);
            out.line("new TypeToken<$T>() {},", responseType);
            out.line("new TypeToken<$L>() {}", requestRecordName);
        }

        out.outdent();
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
    private static Code callerArgument(MethodModel method, MethodParameterInfo param) {
        if (MethodModel.isSecurityContextParam(param)) {
            return Code.of("$T.securityContext(__caller.caller())",
                           SECURITY_CONTEXT);
        }

        if (MethodModel.isPrincipalParam(param)) {
            return Code.of("$T.securityContext(__caller.caller()).principal()",
                           SECURITY_CONTEXT);
        }

        return hasWireRequestRecord(method)
               ? Code.of("(($L) __caller.request()).$L()", wireRequestRecordName(method), param.name())
               : Code.of("(($T) __caller.request())",
                         TypeRef.of(param.type()));
    }

    /// The effective parameter type of a method as source: `Unit` for no parameter, the parameter type for one,
    /// the generated request record for several. The request record is a nested record of the generated class,
    /// named but never imported, so it is literal text, not a [TypeRef].
    static Code effectiveParamType(MethodModel method) {
        return method.hasNoParams()
               ? Code.literal("Unit")
               : method.hasSingleParam()
                 ? Code.of("$T",
                           TypeRef.of(method.parameters().getFirst().type()))
                 : Code.literal(capitalize(method.name()) + "Request");
    }
}
