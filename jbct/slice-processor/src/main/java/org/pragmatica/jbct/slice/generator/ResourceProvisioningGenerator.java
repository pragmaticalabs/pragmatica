// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.jbct.slice.generator;

import javax.annotation.processing.ProcessingEnvironment;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.Modifier;
import javax.lang.model.element.TypeElement;
import javax.lang.model.element.VariableElement;
import javax.lang.model.util.Elements;
import javax.lang.model.util.Types;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.IntStream;

import org.pragmatica.jbct.slice.generator.source.Code;
import org.pragmatica.jbct.slice.generator.source.SourceWriter;
import org.pragmatica.jbct.slice.generator.source.TypeRef;
import org.pragmatica.jbct.slice.model.AnnotatedComponent;
import org.pragmatica.jbct.slice.model.DependencyModel;
import org.pragmatica.jbct.slice.model.ResolvedTopicConstant;
import org.pragmatica.jbct.slice.model.ResourceQualifierModel;
import org.pragmatica.lang.Option;

import static org.pragmatica.jbct.slice.generator.NamingHelpers.lowercaseFirst;
import static org.pragmatica.jbct.slice.generator.NamingHelpers.camelToSnakeCase;


/// Generates the `ctx.resources().provide(...)` expressions for resource dependencies of a slice factory: standard
/// resources, stream and topic publishers, and typed config sections, plus the resource parameters of plain-interface
/// dependencies.
final class ResourceProvisioningGenerator {
    /// Rendered fully qualified in a config expression (`Code`'s `$Q`), so it needs no import and cannot collide with
    /// a user `Option`.
    private static final TypeRef OPTION = TypeRef.of("org.pragmatica.lang.Option");
    private static final TypeRef RESULT = TypeRef.of("org.pragmatica.lang.Result");
    private static final TypeRef TYPED_PUBLISHER = TypeRef.of("org.pragmatica.aether.slice.topic.TypedPublisher");
    private static final TypeRef STRING = TypeRef.of("java.lang.String");
    private static final TypeRef STRING_LIST = TypeRef.of("java.util.List<java.lang.String>");

    /// ConfigFacade require* method per primitive/boxed type.
    private static final Map<TypeRef, String> REQUIRED_PRIMITIVE_METHODS = Map.of(STRING,
                                                                                  "requireString",
                                                                                  TypeRef.of("int"),
                                                                                  "requireInt",
                                                                                  TypeRef.of("java.lang.Integer"),
                                                                                  "requireInt",
                                                                                  TypeRef.of("long"),
                                                                                  "requireLong",
                                                                                  TypeRef.of("java.lang.Long"),
                                                                                  "requireLong",
                                                                                  TypeRef.of("double"),
                                                                                  "requireDouble",
                                                                                  TypeRef.of("java.lang.Double"),
                                                                                  "requireDouble",
                                                                                  TypeRef.of("boolean"),
                                                                                  "requireBoolean",
                                                                                  TypeRef.of("java.lang.Boolean"),
                                                                                  "requireBoolean");

    /// ConfigFacade get* method per optional primitive type.
    private static final Map<TypeRef, String> OPTIONAL_PRIMITIVE_METHODS = Map.of(STRING,
                                                                                  "getString",
                                                                                  TypeRef.of("java.lang.Integer"),
                                                                                  "getInt",
                                                                                  TypeRef.of("java.lang.Long"),
                                                                                  "getLong",
                                                                                  TypeRef.of("java.lang.Double"),
                                                                                  "getDouble",
                                                                                  TypeRef.of("java.lang.Boolean"),
                                                                                  "getBoolean");

    private static final Code UNKNOWN_RESOURCE = Code.literal("ctx.resources().provide(Object.class, \"unknown\")");
    private static final Code BARE_PROVISIONING_CONTEXT = Code.literal("ProvisioningContext.provisioningContext()");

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
        return TypeRef.of(dep.interfaceQualifiedName())
                      .declaration(elements)
                      .map(typeElement -> plainInterfaceResourceParams(dep, typeElement))
                      .or(List.of());
    }

    private List<PlainInterfaceFactoryParam> plainInterfaceResourceParams(DependencyModel dep,
                                                                          TypeElement typeElement) {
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
                                                                                                                                            param.asType(),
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
    Code generateResourceProvideCall(SourceWriter out,
                                     DependencyModel resource,
                                     Map<String, ResolvedTopicConstant> publisherBindings) {
        return resource.resourceQualifier()
                       .map(qualifier -> qualifier.isConfigurationSection()
                                         ? generateConfigSectionCall(out, resource, qualifier)
                                         : generateStandardProvideCall(out, resource, qualifier, publisherBindings))
                       .or(UNKNOWN_RESOURCE);
    }

    private Code generateStandardProvideCall(SourceWriter out,
                                             DependencyModel resource,
                                             ResourceQualifierModel qualifier,
                                             Map<String, ResolvedTopicConstant> publisherBindings) {
        var resourceType = TypeRef.of(qualifier.resourceType());
        var configSection = qualifier.configSection();

        out.register(resourceType);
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
                          ? Code.of("ctx.resources().provide($T.class, $S, $C)",
                                    resourceType,
                                    configSection,
                                    streamProvisioningContext(out, resource))
                          : Code.of("ctx.resources().provide($T.class, $S)",
                                    resourceType,
                                    configSection);
        // Typed-topic publisher: wrap the provisioned Publisher in a TypedPublisher bound to the
        // single-source Topic<T> constant named by @ResourceQualifier(config = "<CONSTANT>") (#396),
        // and provision by the topic NAME resolved from that constant.
        if (resource.isPublisher()) {
            return Option.option(publisherBindings.get(qualifier.configSection()))
                         .map(constant -> typedPublisherProvideCall(resourceType, constant))
                         .or(provideCall);
        }
        // If resource type differs from parameter type, wrap in factory call
        // e.g., @PgSql AnalyticsPersistence -> provide PgSqlConnector, wrap via factory
        if (!resourceType.isSameAs(resource.interfaceQualifiedName())) {
            var factoryClass = TypeRef.of(resource.interfaceQualifiedName() + "Factory");
            var factoryMethod = lowercaseFirst(resource.interfaceSimpleName());

            return Code.of("$C.map($T::$L)", provideCall, factoryClass, factoryMethod);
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
    private Code streamProvisioningContext(SourceWriter out, DependencyModel resource) {
        return resource.partitionKey()
                       .map(component -> partitionKeyContext(out, component))
                       .or(BARE_PROVISIONING_CONTEXT);
    }

    private Code partitionKeyContext(SourceWriter out, AnnotatedComponent component) {
        var keyType = TypeRef.of(component.boxedComponentTypeName());
        var eventType = TypeRef.of(component.ownerQualifiedName());
        // Registered here, not only where rendered: a typed-topic publisher discards this context but its
        // generated file has always imported the key and event types.
        out.register(keyType);
        out.register(eventType);

        return Code.of("ProvisioningContext.provisioningContext().withKeyExtractor((Fn1<$T, $T>) $T::$L)",
                       keyType,
                       eventType,
                       eventType,
                       component.componentName());
    }

    /// Provisioning call for a typed-topic publisher: provisions by the topic NAME resolved from the
    /// single-source `Topic<T>` constant (so the runtime derives the name from the constant, not a
    /// hand-written resources.toml `topic_name`) and wraps the provisioned `Publisher` in a
    /// `TypedPublisher` bound to that constant. Falls back to the constant identifier only for a
    /// cross-module constant whose name literal could not be read from source.
    private Code typedPublisherProvideCall(TypeRef resourceType, ResolvedTopicConstant constant) {
        var holder = TypeRef.of(constant.holderQualifiedName());

        if (context.terraTarget()) {
            return Code.of("ctx.publisher($T.$L)", holder, constant.fieldName());
        }

        var section = constant.topicName().or(constant.configIdentifier());

        return Code.of("ctx.resources().provide($T.class, $S, ProvisioningContext.provisioningContext())$C",
                       resourceType,
                       section,
                       typedPublisherWrap(holder, constant));
    }

    /// The `.map(...)` fragment that wraps a provisioned `Publisher` in a `TypedPublisher` bound to
    /// its single-source `Topic<T>` constant.
    private static Code typedPublisherWrap(TypeRef holder, ResolvedTopicConstant constant) {
        return Code.of(".map(pub -> $T.typedPublisher($T.$L, pub))",
                       TYPED_PUBLISHER,
                       holder,
                       constant.fieldName());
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
    private Code generateConfigSectionCall(SourceWriter out,
                                           DependencyModel resource,
                                           ResourceQualifierModel qualifier) {
        var configType = TypeRef.of(resource.interfaceQualifiedName());
        var factoryParams = analyzeConfigRecordFactory(resource);
        // Registration order the generated file has always had: the config type, the value-object types in
        // parameter order, then Result.
        out.register(configType);
        factoryParams.forEach(param -> param.valueObject()
                                            .onPresent(vo -> out.register(vo.type())));
        out.register(RESULT);
        if (factoryParams.isEmpty()) {
            // No factory method found or no params — fall back to no-arg constructor via Result
            return Code.of("Result.success(new $T()).async()",
                           configType);
        }

        var members = configAccessExpressions(factoryParams, "ctx.config()", qualifier.configSection());

        return configParseExpression(out,
                                     members,
                                     configType,
                                     lowercaseFirst(resource.interfaceSimpleName()),
                                     ".async()");
    }

    /// One config access expression per factory parameter, each reading `configSection` through `configPrefix`.
    static List<Code> configAccessExpressions(List<ConfigFieldParam> params,
                                              String configPrefix,
                                              String configSection) {
        return params.stream()
                     .map(param -> param.configAccessExpression(configPrefix,
                                                                configSection,
                                                                camelToSnakeCase(param.name())))
                     .toList();
    }

    /// The expression that reads every member and builds the config record through its factory: a flat
    /// `Result.all(...)` up to `BatchedAll.MAX_FLAT_ARITY` members, batched beyond it. `suffix` is appended verbatim.
    static Code configParseExpression(SourceWriter out,
                                      List<Code> members,
                                      TypeRef configType,
                                      String factoryMethod,
                                      String suffix) {
        if (members.size() > BatchedAll.MAX_FLAT_ARITY) {
            // TRANSITIONAL: BatchedAll still takes and answers expression text, so the members are rendered here.
            var leafNames = IntStream.rangeClosed(1, members.size()).mapToObj(i -> "c" + i).toList();

            return Code.literal(BatchedAll.renderConfigExpression("Result",
                                                                  members.stream().map(out::render).toList(),
                                                                  leafNames,
                                                                  out.render(Code.of("$T", configType)),
                                                                  factoryMethod,
                                                                  suffix));
        }

        return Code.of("Result.all(\n                $C\n            ).flatMap($T::$L)$L",
                       Code.join(members, ",\n                "),
                       configType,
                       factoryMethod,
                       suffix);
    }

    /// Analyze a config record's factory method to extract parameter names and types.
    List<ConfigFieldParam> analyzeConfigRecordFactory(DependencyModel dep) {
        return TypeRef.of(dep.interfaceQualifiedName())
                      .declaration(elements)
                      .map(typeElement -> configRecordFactoryParams(dep, typeElement))
                      .or(List.of());
    }

    private List<ConfigFieldParam> configRecordFactoryParams(DependencyModel dep, TypeElement typeElement) {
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
                         .map(p -> ConfigFieldParam.fromParameter(p, elements))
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
    /// `valueObject` is present exactly for the two value-object kinds.
    record ConfigFieldParam(String name,
                            ConfigAccessKind kind,
                            String facadeMethod,
                            Option<ValueObjectInfo> valueObject) {
        static ConfigFieldParam fromParameter(VariableElement param, Elements elements) {
            return analyzeType(param.getSimpleName().toString(),
                               TypeRef.of(param.asType()),
                               elements);
        }

        private static ConfigFieldParam analyzeType(String paramName, TypeRef type, Elements elements) {
            // Check for Option<X> wrapper
            if (type.isParameterizationOf(OPTION)) {
                return analyzeOptionType(paramName, type, elements);
            }
            // Check for List<String>
            if (type.equals(STRING_LIST)) {
                return new ConfigFieldParam(paramName,
                                            ConfigAccessKind.REQUIRED_STRING_LIST,
                                            "requireStringList",
                                            Option.none());
            }
            // Check for primitive/boxed types
            return Option.option(REQUIRED_PRIMITIVE_METHODS.get(type))
                         .map(method -> new ConfigFieldParam(paramName,
                                                             ConfigAccessKind.REQUIRED_PRIMITIVE,
                                                             method,
                                                             Option.none()))
                         // Check for value object with JBCT factory
                         .or(() -> analyzeValueObjectType(paramName, type, elements));
        }

        private static ConfigFieldParam analyzeOptionType(String paramName, TypeRef type, Elements elements) {
            var innerType = type.argumentOf(OPTION).or(type);

            return Option.option(OPTIONAL_PRIMITIVE_METHODS.get(innerType))
                         .map(method -> new ConfigFieldParam(paramName,
                                                             ConfigAccessKind.OPTIONAL_PRIMITIVE,
                                                             method,
                                                             Option.none()))
                         // Optional value object: Option<Url> → getString folded into Result<Option<Url>> via the factory
                         .orElse(() -> findValueObjectFactory(innerType, elements).map(vo -> new ConfigFieldParam(paramName,
                                                                                                                  ConfigAccessKind.OPTIONAL_VALUE_OBJECT,
                                                                                                                  "getString",
                                                                                                                  Option.some(vo))))
                         // Unknown optional type — fall back to optional string
                         .or(() -> new ConfigFieldParam(paramName,
                                                        ConfigAccessKind.OPTIONAL_PRIMITIVE,
                                                        "getString",
                                                        Option.none()));
        }

        private static ConfigFieldParam analyzeValueObjectType(String paramName, TypeRef type, Elements elements) {
            return findValueObjectFactory(type, elements).map(vo -> new ConfigFieldParam(paramName,
                                                                                         ConfigAccessKind.REQUIRED_VALUE_OBJECT,
                                                                                         "requireString",
                                                                                         Option.some(vo)))
                                         // Unknown type without factory — fall back to requireString
                                         .or(() -> new ConfigFieldParam(paramName,
                                                                        ConfigAccessKind.REQUIRED_PRIMITIVE,
                                                                        "requireString",
                                                                        Option.none()));
        }

        /// Check if a type has a JBCT factory method: static typeName(String) returning Result<T>.
        private static Option<ValueObjectInfo> findValueObjectFactory(TypeRef type, Elements elements) {
            return type.declaration(elements)
                       .flatMap(typeElement -> valueObjectFactoryOf(type, typeElement));
        }

        private static Option<ValueObjectInfo> valueObjectFactoryOf(TypeRef type, TypeElement typeElement) {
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

                var paramType = TypeRef.of(method.getParameters().getFirst().asType());

                if (!paramType.equals(STRING)) {
                    continue;
                }

                if (TypeRef.of(method.getReturnType()).isParameterizationOf(RESULT)) {
                    return Option.some(new ValueObjectInfo(type, factoryName));
                }
            }

            return Option.none();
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
        Code configAccessExpression(String configPrefix, String section, String tomlKey) {
            var configCall = Code.of("$L.$L($S, $S)", configPrefix, facadeMethod, section, tomlKey);

            return switch (kind) {
                case REQUIRED_PRIMITIVE, REQUIRED_STRING_LIST -> configCall;
                // #1098: the typed get* answer Result<Option<T>> — a malformed value is a failure
                // that must reach Result.all; only getString is a bare Option<String> to wrap.
                case OPTIONAL_PRIMITIVE -> "getString".equals(facadeMethod)
                                           ? Code.of("Result.success($C)", configCall)
                                           : configCall;
                case REQUIRED_VALUE_OBJECT -> valueObject.map(vo -> Code.of("$C.flatMap($T::$L)",
                                                                            configCall,
                                                                            vo.type(),
                                                                            vo.factoryMethodName())).or(configCall);
                // #1429: a present but invalid value fails the chain with the factory's own cause, as the
                // typed get* readers do since #1098; nothing validates it earlier, so it must never be unwrapped.
                case OPTIONAL_VALUE_OBJECT -> valueObject.map(vo -> optionalValueObject(configCall, vo)).or(configCall);
            };
        }

        private static Code optionalValueObject(Code configCall, ValueObjectInfo vo) {
            return Code.of("$C.fold(() -> Result.<$Q<$T>>success($Q.none()), s -> $T.$L(s).map($Q::some))",
                           configCall,
                           OPTION,
                           vo.type(),
                           OPTION,
                           vo.type(),
                           vo.factoryMethodName(),
                           OPTION);
        }
    }

    /// Info about a detected JBCT value object factory method: the value object's type and its factory's name.
    record ValueObjectInfo(TypeRef type, String factoryMethodName) {}
}
