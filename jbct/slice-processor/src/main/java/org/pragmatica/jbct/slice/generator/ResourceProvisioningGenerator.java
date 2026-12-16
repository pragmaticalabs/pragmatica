// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.jbct.slice.generator;

import javax.annotation.processing.ProcessingEnvironment;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.Modifier;
import javax.lang.model.type.TypeMirror;
import javax.lang.model.util.Elements;
import javax.lang.model.util.Types;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.pragmatica.jbct.slice.generator.source.ImportTracker;
import org.pragmatica.jbct.slice.model.AnnotatedComponent;
import org.pragmatica.jbct.slice.model.DependencyModel;
import org.pragmatica.jbct.slice.model.ResolvedTopicConstant;
import org.pragmatica.jbct.slice.model.ResourceQualifierModel;
import org.pragmatica.lang.Option;

import static org.pragmatica.jbct.slice.generator.NamingHelpers.escapeJavaString;
import static org.pragmatica.jbct.slice.generator.NamingHelpers.lowercaseFirst;
import static org.pragmatica.jbct.slice.generator.NamingHelpers.camelToSnakeCase;


/// Generates the `ctx.resources().provide(...)` expressions for resource dependencies of a slice factory: standard
/// resources, stream and topic publishers, and typed config sections, plus the resource parameters of plain-interface
/// dependencies.
final class ResourceProvisioningGenerator {
    private final GeneratorContext context;
    private final ProcessingEnvironment processingEnv;
    private final Elements elements;
    private final Types types;

    ResourceProvisioningGenerator(GeneratorContext context) {
        this.context = context;
        this.processingEnv = context.processingEnv();
        this.elements = context.elements();
        this.types = context.types();
    }

    /// Analyze a plain interface's factory method for @ResourceQualifier-annotated parameters.
    List<PlainInterfaceFactoryParam> analyzePlainInterfaceResourceParams(DependencyModel dep) {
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

    /// Generate resource provisioning call: ctx.resources().provide(Type.class, "config.section")
    /// Publisher and stream resources require ProvisioningContext for runtime extensions.
    /// When the resource type differs from the parameter type (e.g., @PgSql persistence interfaces),
    /// wraps the connector in a factory call: InterfaceFactory.interface(connector).
    String generateResourceProvideCall(DependencyModel resource,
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
        if (context.terraTarget()) {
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
    List<ConfigFieldParam> analyzeConfigRecordFactory(DependencyModel dep, ImportTracker importTracker) {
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
    enum ConfigAccessKind {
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
    record ConfigFieldParam(String name,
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
    record ValueObjectInfo(String factoryMethodName) {}
}
