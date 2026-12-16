// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.jbct.slice.generator;

import javax.annotation.processing.ProcessingEnvironment;
import java.io.PrintWriter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import org.pragmatica.jbct.slice.generator.source.Code;
import org.pragmatica.jbct.slice.generator.source.ImportTracker;
import org.pragmatica.jbct.slice.generator.source.SourceWriter;
import org.pragmatica.jbct.slice.generator.source.TypeRef;
import org.pragmatica.jbct.slice.model.DependencyModel;
import org.pragmatica.jbct.slice.model.MethodModel;
import org.pragmatica.jbct.slice.model.MethodModel.MethodParameterInfo;
import org.pragmatica.jbct.slice.model.PlainInterfaceModel;
import org.pragmatica.jbct.slice.model.SliceModel;

import static org.pragmatica.jbct.slice.generator.NamingHelpers.escapeJavaString;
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
    private static final String CONTEXTUAL_EVENT_TYPE = "org.pragmatica.aether.slice.topic.ContextualEvent";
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

    void generateCreateSliceMethod(PrintWriter out,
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
        // TRANSITIONAL (#3931): the writer wraps this method's `out` and tracker until this file is converted; depth 3 is
        // the 12-space indent of the lines around it.
        codecs.generateCodecOverride(SourceWriter.sourceWriter(out, importTracker, 3), model, proxyMethodsCache);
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
