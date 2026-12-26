// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.jbct.slice.model;

import javax.annotation.processing.ProcessingEnvironment;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.Modifier;
import javax.lang.model.element.TypeElement;
import javax.lang.model.element.VariableElement;
import javax.lang.model.type.DeclaredType;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.stream.Stream;
import java.util.stream.Collectors;

import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.utils.Causes;


public record SliceModel(String packageName,
                         String simpleName,
                         String qualifiedName,
                         List<MethodModel> methods,
                         List<DependencyModel> dependencies,
                         ExecutableElement factoryMethod,
                         FactoryReturnKind factoryReturnKind,
                         List<PlainInterfaceModel> plainInterfaceModels) {
    public enum FactoryReturnKind {
        DIRECT,
        RESULT,
        OPTION,
        PROMISE
    }

    public SliceModel {
        methods = List.copyOf(methods);
        dependencies = List.copyOf(dependencies);
        plainInterfaceModels = List.copyOf(plainInterfaceModels);
    }

    public static Result<SliceModel> sliceModel(TypeElement element, ProcessingEnvironment env) {
        var packageName = env.getElementUtils().getPackageOf(element).getQualifiedName().toString();
        var simpleName = element.getSimpleName().toString();
        var qualifiedName = element.getQualifiedName().toString();

        return extractMethods(element, env).flatMap(methods -> validateNoOverloads(methods).flatMap(_ -> findFactoryMethod(element,
                                                                                                                           simpleName).flatMap(factoryMethod -> validateReturnType(factoryMethod,
                                                                                                                                                                                   qualifiedName).flatMap(_2 -> extractDependencies(factoryMethod,
                                                                                                                                                                                                                                    env).flatMap(dependencies -> validateNoDuplicateResources(dependencies).flatMap(_3 -> buildPlainInterfaceModels(dependencies,
                                                                                                                                                                                                                                                                                                                                                    env).map(plainModels -> assembleSliceModel(packageName,
                                                                                                                                                                                                                                                                                                                                                                                               simpleName,
                                                                                                                                                                                                                                                                                                                                                                                               qualifiedName,
                                                                                                                                                                                                                                                                                                                                                                                               methods,
                                                                                                                                                                                                                                                                                                                                                                                               dependencies,
                                                                                                                                                                                                                                                                                                                                                                                               factoryMethod,
                                                                                                                                                                                                                                                                                                                                                                                               plainModels,
                                                                                                                                                                                                                                                                                                                                                                                               env))))))));
    }

    private static SliceModel assembleSliceModel(String packageName,
                                                 String simpleName,
                                                 String qualifiedName,
                                                 List<MethodModel> methods,
                                                 List<DependencyModel> dependencies,
                                                 ExecutableElement factoryMethod,
                                                 List<PlainInterfaceModel> plainModels,
                                                 ProcessingEnvironment env) {
        return new SliceModel(packageName,
                              simpleName,
                              qualifiedName,
                              methods,
                              dependencies,
                              factoryMethod,
                              detectReturnKind(factoryMethod),
                              plainModels);
    }

    /// Pair of step parameter name and its annotated method.
    public record TransitiveMethod(String stepParamName, MethodModel method) {
        public String qualifiedMethodName() {
            return stepParamName + capitalize(method.name());
        }

        private static String capitalize(String name) {
            if (name == null || name.isEmpty()) {
                return "";
            }

            return Character.toUpperCase(name.charAt(0)) + name.substring(1);
        }
    }

    /// Get all transitive reactive methods with qualified names.
    public List<TransitiveMethod> transitiveReactiveMethods() {
        return plainInterfaceModels.stream()
                                   .filter(PlainInterfaceModel::hasAnnotatedMethods)
                                   .flatMap(step -> step.annotatedMethods()
                                                        .stream()
                                                        .filter(MethodModel::hasAnyReactive)
                                                        .map(m -> new TransitiveMethod(step.parameterName(),
                                                                                       m)))
                                   .toList();
    }

    /// Check if any plain interface has annotated methods at all.
    public boolean hasTransitiveAnnotatedMethods() {
        return plainInterfaceModels.stream()
                                   .anyMatch(PlainInterfaceModel::hasAnnotatedMethods);
    }

    /// Every resource a parameter of this slice's factories declares: the slice factory's own, then those of each
    /// plain-interface step factory. The one list the generated provisions, topic bindings, codecs and manifest
    /// are all derived from.
    public List<DependencyModel> factoryResources() {
        return Stream.concat(dependencies.stream().filter(DependencyModel::isResource),
                             plainInterfaceModels.stream().flatMap(step -> step.dependencies()
                                                                               .stream()))
                     .toList();
    }

    /// The resources the step factory behind the slice factory parameter `parameterName` declares, in order.
    public List<DependencyModel> stepResources(String parameterName) {
        return plainInterfaceModels.stream()
                                   .filter(step -> step.parameterName()
                                                       .equals(parameterName))
                                   .flatMap(step -> step.dependencies()
                                                        .stream())
                                   .toList();
    }

    /// Build PlainInterfaceModel instances for plain interface dependencies,
    /// scanning their methods for reactive annotations (subscriptions, scheduled, etc.).
    private static Result<List<PlainInterfaceModel>> buildPlainInterfaceModels(List<DependencyModel> dependencies,
                                                                               ProcessingEnvironment env) {
        return Result.allOf(dependencies.stream()
                                        .filter(DependencyModel::isPlainInterface)
                                        .map(dep -> plainInterfaceModel(dep, env))
                                        .toList());
    }

    private static Result<PlainInterfaceModel> plainInterfaceModel(DependencyModel dep, ProcessingEnvironment env) {
        var factoryMethodName = Character.toLowerCase(dep.interfaceSimpleName().charAt(0)) + dep.interfaceSimpleName()
                                                                                                .substring(1);

        return Result.all(stepFactoryResources(dep, factoryMethodName, env),
                          scanPlainInterfaceAnnotatedMethods(dep, env)).map((resources, annotatedMethods) -> new PlainInterfaceModel(dep.interfaceLocalName(),
                                                                                                                                     factoryMethodName,
                                                                                                                                     dep.parameterName(),
                                                                                                                                     resources,
                                                                                                                                     annotatedMethods));
    }

    /// The `@ResourceQualifier` parameters of a step's factory, modelled exactly as slice factory parameters are and
    /// named `step_parameter`, the variable the generated factory provisions them into.
    private static Result<List<DependencyModel>> stepFactoryResources(DependencyModel step,
                                                                      String factoryMethodName,
                                                                      ProcessingEnvironment env) {
        var typeElement = env.getElementUtils().getTypeElement(step.interfaceQualifiedName());

        if (typeElement == null) {
            return Result.success(List.of());
        }

        return Result.allOf(typeElement.getEnclosedElements()
                                       .stream()
                                       .filter(e -> e.getKind() == ElementKind.METHOD)
                                       .map(ExecutableElement.class::cast)
                                       .filter(m -> m.getModifiers()
                                                     .contains(Modifier.STATIC) && m.getSimpleName()
                                                                                    .toString()
                                                                                    .equals(factoryMethodName))
                                       .limit(1)
                                       .flatMap(m -> m.getParameters()
                                                      .stream())
                                       .filter(param -> ResourceQualifierModel.fromParameter(param, env).isPresent())
                                       .map(param -> stepFactoryResource(step, param, env))
                                       .toList());
    }

    private static Result<DependencyModel> stepFactoryResource(DependencyModel step,
                                                               VariableElement param,
                                                               ProcessingEnvironment env) {
        return DependencyModel.dependencyModel(param, env).map(model -> model.renamed(step.parameterName()
                                                                                     + "_" + model.parameterName()));
    }

    /// Scan a plain interface's non-static, non-default methods for reactive annotations. An annotated method with an
    /// invalid signature fails the scan, as it does on the slice itself: left out, its handler would never run.
    private static Result<List<MethodModel>> scanPlainInterfaceAnnotatedMethods(DependencyModel dep,
                                                                                ProcessingEnvironment env) {
        var typeElement = env.getElementUtils().getTypeElement(dep.interfaceQualifiedName());

        if (typeElement == null) {
            return Result.success(List.of());
        }

        var annotated = new ArrayList<Result<MethodModel>>();

        for (var enclosed : typeElement.getEnclosedElements()) {
            if (enclosed.getKind() != ElementKind.METHOD) {
                continue;
            }

            var method = (ExecutableElement) enclosed;

            if (method.getModifiers().contains(Modifier.STATIC) || method.getModifiers().contains(Modifier.DEFAULT)) {
                continue;
            }

            var annotations = MethodModel.extractMethodAnnotations(method, env);

            if (MethodModel.hasReactiveAnnotations(annotations)) {
                annotated.add(stepMethodModel(dep, method, env));
            }
        }

        return Result.allOf(annotated);
    }

    private static Result<MethodModel> stepMethodModel(DependencyModel step,
                                                       ExecutableElement method,
                                                       ProcessingEnvironment env) {
        return MethodModel.methodModel(method, env).mapError(cause -> Causes.cause("Step interface '" + step.interfaceLocalName()
                                                                                  + "': " + cause.message()));
    }

    private static Result<List<MethodModel>> extractMethods(TypeElement element, ProcessingEnvironment env) {
        var results = element.getEnclosedElements()
                             .stream()
                             .filter(e -> e.getKind() == ElementKind.METHOD)
                             .map(e -> (ExecutableElement) e)
                             .filter(m -> !m.getModifiers()
                                            .contains(Modifier.STATIC))
                             .filter(m -> !m.getModifiers()
                                            .contains(Modifier.DEFAULT))
                             .map(m -> MethodModel.methodModel(m, env))
                             .toList();

        return Result.allOf(results);
    }

    private static Result<Unit> validateNoOverloads(List<MethodModel> methods) {
        var duplicateNames = methods.stream()
                                    .collect(Collectors.groupingBy(MethodModel::name,
                                                                   Collectors.counting()))
                                    .entrySet()
                                    .stream()
                                    .filter(e -> e.getValue() > 1)
                                    .map(java.util.Map.Entry::getKey)
                                    .toList();

        if (!duplicateNames.isEmpty()) {
            return Causes.cause("Overloaded slice methods not supported: " + String.join(", ", duplicateNames)
                               + ". Use distinct method names — runtime dispatches by name.").result();
        }

        return Result.unitResult();
    }

    private static Result<ExecutableElement> findFactoryMethod(TypeElement element, String simpleName) {
        var expectedName = Character.toLowerCase(simpleName.charAt(0)) + simpleName.substring(1);

        return element.getEnclosedElements()
                      .stream()
                      .filter(e -> e.getKind() == ElementKind.METHOD)
                      .map(e -> (ExecutableElement) e)
                      .filter(m -> m.getModifiers()
                                    .contains(Modifier.STATIC))
                      .filter(m -> m.getSimpleName()
                                    .toString()
                                    .equals(expectedName))
                      .findFirst()
                      .map(Result::success)
                      .orElseGet(() -> Causes.cause("No factory method found: " + expectedName + "(...)").result());
    }

    private static Result<List<DependencyModel>> extractDependencies(ExecutableElement factoryMethod,
                                                                     ProcessingEnvironment env) {
        var results = factoryMethod.getParameters()
                                   .stream()
                                   .map(param -> DependencyModel.dependencyModel(param, env))
                                   .toList();

        return Result.allOf(results);
    }

    /// Validate that no two resource dependencies share the same (type, config) pair.
    private static Result<Unit> validateNoDuplicateResources(List<DependencyModel> dependencies) {
        var seen = new HashMap<String, String>();  // key: "type:config" -> paramName
        for (var dep : dependencies) {
            if (dep.isResource()) {
                var result = checkDuplicateResource(dep, seen);

                if (result.isFailure()) {
                    return result;
                }
            }
        }

        return Result.unitResult();
    }

    private static Result<Unit> checkDuplicateResource(DependencyModel dep, HashMap<String, String> seen) {
        return dep.resourceQualifier()
                  .toResult(Causes.cause("Resource dep without qualifier: " + dep.parameterName()))
                  .flatMap(rq -> {
                               // Skip dedup for factory-wrapped resources (e.g., @PgSql persistence interfaces)
                               // — they share a connector but produce different typed instances
                               if (!rq.resourceType()
                                      .toString()
                                      .equals(dep.interfaceQualifiedName())) {
                                   return Result.unitResult();
                               }

                               return checkDuplicate(rq,
                                                     dep.parameterName(),
                                                     seen);
                           });
    }

    private static Result<Unit> checkDuplicate(ResourceQualifierModel rq,
                                               String paramName,
                                               HashMap<String, String> seen) {
        var key = rq.deduplicationKey();
        var existing = seen.put(key, paramName);

        if (existing != null) {
            return Causes.cause("Duplicate resource dependency: parameters '" + existing
                               + "' and '" + paramName
                               + "' both provision " + rq.resourceTypeSimpleName()
                               + " with config '" + rq.configSection()
                               + "'").result();
        }

        return Result.unitResult();
    }

    private static FactoryReturnKind detectReturnKind(ExecutableElement factoryMethod) {
        var returnType = factoryMethod.getReturnType();

        if (returnType instanceof DeclaredType dt) {
            var element = dt.asElement();

            if (element instanceof TypeElement te) {
                var qualifiedName = te.getQualifiedName().toString();

                return switch (qualifiedName) {
                    case "org.pragmatica.lang.Result" -> FactoryReturnKind.RESULT;
                    case "org.pragmatica.lang.Option" -> FactoryReturnKind.OPTION;
                    case "org.pragmatica.lang.Promise" -> FactoryReturnKind.PROMISE;
                    default -> FactoryReturnKind.DIRECT;
                };
            }
        }

        return FactoryReturnKind.DIRECT;
    }

    private static Result<Unit> validateReturnType(ExecutableElement factoryMethod, String sliceQualifiedName) {
        var returnKind = detectReturnKind(factoryMethod);

        if (returnKind == FactoryReturnKind.DIRECT) {
            return Result.unitResult();
        }

        var returnType = factoryMethod.getReturnType();

        if (returnType instanceof DeclaredType dt && !dt.getTypeArguments().isEmpty()) {
            var typeArg = dt.getTypeArguments().getFirst().toString();

            if (!typeArg.equals(sliceQualifiedName)) {
                return Causes.cause("Factory method return type " + returnKind
                                   + "<" + typeArg
                                   + "> does not match slice type " + sliceQualifiedName).result();
            }
        }

        return Result.unitResult();
    }

    /// Check if any method has interceptors.
    public boolean hasMethodInterceptors() {
        return methods.stream()
                      .anyMatch(MethodModel::hasInterceptors);
    }

    /// Get all methods that have stream subscriptions.
    public List<MethodModel> streamSubscriptionMethods() {
        return methods.stream()
                      .filter(MethodModel::hasStreamSubscriptions)
                      .toList();
    }

    /// Check if any method has config update subscriptions.
    public boolean hasConfigUpdateSubscriptions() {
        return methods.stream()
                      .anyMatch(MethodModel::hasConfigUpdateSubscriptions);
    }

    /// Get all methods that have config update subscriptions.
    public List<MethodModel> configUpdateMethods() {
        return methods.stream()
                      .filter(MethodModel::hasConfigUpdateSubscriptions)
                      .toList();
    }

    public String factoryMethodName() {
        return factoryMethod.getSimpleName()
                            .toString();
    }
}
