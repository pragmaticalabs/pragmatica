// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.jbct.slice.generator;

import javax.annotation.processing.Filer;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.TypeMirror;
import javax.tools.StandardLocation;
import java.io.OutputStreamWriter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.pragmatica.jbct.slice.model.DependencyModel;
import org.pragmatica.jbct.slice.model.MethodModel;
import org.pragmatica.jbct.slice.model.MethodModel.ReactiveMethodBinding;
import org.pragmatica.jbct.slice.model.ResolvedTopicConstant;
import org.pragmatica.jbct.slice.model.ResourceQualifierModel;
import org.pragmatica.jbct.slice.model.SliceModel;
import org.pragmatica.jbct.slice.model.SliceModel.TransitiveMethod;
import org.pragmatica.jbct.slice.routing.RouteConfig;
import org.pragmatica.jbct.slice.routing.RouteDsl;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.serialization.MessageFormat;


public class ManifestGenerator {
    /// Envelope bumped 1006 -> 1007: value-object HTTP path/query segments now bind through the VO's
    /// `ValueMapping` (`static ValueMapping<Self, P> valueMapping()`), so generated `*Routes` compose
    /// the framework `String -> P` parser with the VO's `lift` (`PathParameter.aXxx().mapped(...)` /
    /// `QueryParameter.aXxx(name).mapped(...)`) and a lift failure yields a typed 400 (#397).
    ///
    /// FROZEN AT 1000 UNTIL GA (owner ruling 2026-07-18, recorded on #386): pre-GA envelope evolution
    /// rides WITHOUT version bumps — the rc series is rebuild-together, so the stamp is a
    /// compatibility gate, not a structural dispatch (SliceManifest checks set membership only).
    /// Historical stamps 1000-1007 remain accepted (SliceManifest.SUPPORTED_ENVELOPE_VERSIONS) so
    /// rc2-built artifacts keep loading. Version bumps resume at GA under the GA versioning policy.
    static final int ENVELOPE_FORMAT_VERSION = 1000;

    private final Filer filer;
    private final DependencyVersionResolver versionResolver;
    private final Map<String, String> options;
    private final Function<SliceModel, List<DependencyModel>> provisionedResources;
    private final MessageFormats messageFormats;

    /// Answers the written format of a message type, if the binding names one; `address` names its topic or stream in a
    /// warning.
    @FunctionalInterface
    public interface MessageFormats {
        MessageFormat format(SliceModel model, String address, Option<TypeMirror> type);
    }

    /// `provisionedResources` answers what the generated factory of a slice provisions
    /// ([FactoryClassGenerator#provisionedResources]): the manifest names those resources and no others.
    public ManifestGenerator(Filer filer,
                             DependencyVersionResolver versionResolver,
                             Map<String, String> options,
                             Function<SliceModel, List<DependencyModel>> provisionedResources,
                             MessageFormats messageFormats) {
        this.filer = filer;
        this.versionResolver = versionResolver;
        this.options = options;
        this.provisionedResources = provisionedResources;
        this.messageFormats = messageFormats;
    }

    private String getArtifactFromEnv() {
        var groupId = options.getOrDefault("slice.groupId", "unknown");
        var artifactId = options.getOrDefault("slice.artifactId", "unknown");

        return groupId + ":" + artifactId;
    }

    /// Generate per-slice manifest with class listings for multi-artifact packaging.
    /// Written to META-INF/slice/{SliceName}.manifest
    public Result<Unit> generateSliceManifest(SliceModel model) {
        return generateSliceManifest(model, Option.none(), Option.none(), Map.of());
    }

    /// Generate per-slice manifest with optional Routes class.
    /// Written to META-INF/slice/{SliceName}.manifest
    /// The manifest key naming the section a routed slice's JSON codec settings are bound from (#2378).
    public static final String JSON_SETTINGS_SECTION_KEY = "json.settings.section";
    public static final String JSON_SETTINGS_SECTION = "json";

    public Result<Unit> generateSliceManifest(SliceModel model, Option<String> routesClass) {
        return generateSliceManifest(model, routesClass, Option.none(), Map.of());
    }

    /// Generate per-slice manifest with optional Routes class and route configuration.
    /// Written to META-INF/slice/{SliceName}.manifest
    public Result<Unit> generateSliceManifest(SliceModel model,
                                              Option<String> routesClass,
                                              Option<RouteConfig> routeConfig) {
        return generateSliceManifest(model, routesClass, routeConfig, Map.of());
    }

    /// Generate per-slice manifest, threading the resolved single-source `Topic<T>` constants (#396)
    /// so typed pub/sub blocks carry a `topicName` derived from the constant rather than a
    /// resources.toml section.
    public Result<Unit> generateSliceManifest(SliceModel model,
                                              Option<String> routesClass,
                                              Option<RouteConfig> routeConfig,
                                              Map<String, ResolvedTopicConstant> topicBindings) {
        try {
            var props = new Properties();
            var sliceName = model.simpleName();
            // Set context for resolving local dependencies
            var groupId = options.getOrDefault("slice.groupId", "unknown");
            var artifactId = options.getOrDefault("slice.artifactId", "unknown");

            versionResolver.setSliceContext(model.packageName(), groupId, artifactId);
            // Slice identification
            props.setProperty("slice.name", sliceName);
            props.setProperty("slice.interface", model.qualifiedName());
            props.setProperty("slice.artifactSuffix", toKebabCase(sliceName));
            props.setProperty("slice.package", model.packageName());
            props.setProperty("slice.factory", model.packageName() + "." + sliceName + "Factory");
            // Implementation classes
            var implClasses = collectImplClasses(model, routesClass);

            props.setProperty("impl.classes", String.join(",", implClasses));
            // Request/Response types from methods
            var requestTypes = collectRequestTypes(model);
            var responseTypes = collectResponseTypes(model);

            props.setProperty("request.classes", String.join(",", requestTypes));
            props.setProperty("response.classes", String.join(",", responseTypes));
            // Artifact coordinates
            props.setProperty("base.artifact", getArtifactFromEnv());
            props.setProperty("slice.artifactId", getArtifactIdFromEnv() + "-" + toKebabCase(sliceName));
            // Dependencies for blueprint generation (slice dependencies only: no resources, no plain-interface steps)
            var dependencies = model.dependencies().stream().filter(DependencyModel::isSliceDependency).toList();

            props.setProperty("dependencies.count",
                              String.valueOf(dependencies.size()));
            int index = 0;

            for (var dep : dependencies) {
                var prefix = "dependency." + index + ".";

                props.setProperty(prefix + "interface", dep.interfaceQualifiedName());
                var resolved = versionResolver.resolve(dep);

                props.setProperty(prefix + "artifact",
                                  resolved.sliceArtifact().or(() -> ""));
                props.setProperty(prefix + "version",
                                  resolved.version().or(() -> "UNRESOLVED"));
                index++;
            }
            // Everything the factory provisions; the indexed sections name each type and config section once
            var provisioned = provisionedResources.apply(model);
            var declared = oncePerSection(provisioned);
            // Resources (exclude publishers and stream resources — they get their own sections)
            var resources = declared.stream().filter(dep -> !dep.isPublisher() && !dep.isStreamResource()).toList();

            props.setProperty("resources.count",
                              String.valueOf(resources.size()));
            for (int resIndex = 0; resIndex < resources.size(); resIndex++) {
                var resPrefix = "resource." + resIndex + ".";

                resources.get(resIndex)
                         .resourceQualifier()
                         .onPresent(rq -> writeResourceProperties(props, resPrefix, rq));
            }
            // HTTP routes
            routeConfig.onPresent(config -> writeRouteProperties(props, config));
            // Slice config file path (for blueprint generator to read)
            props.setProperty("config.file", "slices/" + sliceName + ".toml");
            // Reactive bindings (unified format for all reactive annotations)
            writeReactiveBindings(props, model, topicBindings);
            // Publisher message types (for serializer registration)
            var publishMessageTypes = provisioned.stream()
                                                 .filter(dep -> dep.isPublisher())
                                                 .flatMap(dep -> dep.publisherMessageType()
                                                                    .stream())
                                                 .filter(name2 -> !ProvidedTypes.isProvided(name2))
                                                 .distinct()
                                                 .collect(Collectors.toList());

            if (!publishMessageTypes.isEmpty()) {
                props.setProperty("publish.message.classes", String.join(",", publishMessageTypes));
            }
            // Publisher topics (enriched - config section + message type)
            var publishers = declared.stream().filter(DependencyModel::isPublisher).toList();

            props.setProperty("publish.topics.count",
                              String.valueOf(publishers.size()));
            for (int pubIndex = 0; pubIndex < publishers.size(); pubIndex++) {
                var pubPrefix = "publish.topic." + pubIndex + ".";

                publishers.get(pubIndex)
                          .resourceQualifier()
                          .onPresent(rq -> writeTopicConfig(props,
                                                            pubPrefix,
                                                            rq.configSection(),
                                                            topicBindings));
                publishers.get(pubIndex)
                          .publisherMessageType()
                          .onPresent(mt -> props.setProperty(pubPrefix + "messageType", mt));
                writeMessageFormat(props,
                                   pubPrefix,
                                   model,
                                   "topic",
                                   publishers.get(pubIndex).messageType());
            }
            // Stream publisher metadata
            var streamPublishers = declared.stream().filter(DependencyModel::isStreamPublisher).toList();

            props.setProperty("stream.publishers.count",
                              String.valueOf(streamPublishers.size()));
            for (int spIndex = 0; spIndex < streamPublishers.size(); spIndex++) {
                var spPrefix = "stream.publisher." + spIndex + ".";
                var sp = streamPublishers.get(spIndex);

                sp.resourceQualifier().onPresent(rq -> props.setProperty(spPrefix + "config", rq.configSection()));
                sp.streamEventType().onPresent(et -> props.setProperty(spPrefix + "eventType", et));
                writeMessageFormat(props, spPrefix, model, "stream", sp.messageType());
            }
            // Stream access metadata
            var streamAccessDeps = declared.stream().filter(DependencyModel::isStreamAccess).toList();

            props.setProperty("stream.access.count",
                              String.valueOf(streamAccessDeps.size()));
            for (int saIndex = 0; saIndex < streamAccessDeps.size(); saIndex++) {
                var saPrefix = "stream.access." + saIndex + ".";
                var sa = streamAccessDeps.get(saIndex);

                sa.resourceQualifier().onPresent(rq -> props.setProperty(saPrefix + "config", rq.configSection()));
                sa.streamEventType().onPresent(et -> props.setProperty(saPrefix + "eventType", et));
                writeMessageFormat(props, saPrefix, model, "stream", sa.messageType());
            }
            // Stream event codec classes (union of all stream event types)
            var streamEventTypes = collectStreamEventTypes(model, provisioned);

            if (!streamEventTypes.isEmpty()) {
                props.setProperty("stream.event.classes", String.join(",", streamEventTypes));
            }
            // Metadata
            // No generation timestamp: a manifest that differs run to run makes the slice jar non-reproducible, and
            // a write-once artifact repository then refuses a rebuilt jar of an unchanged commit (#1778).
            props.setProperty("envelope.version", String.valueOf(ENVELOPE_FORMAT_VERSION));
            // #2378: a slice with routes provisions its JSON codec settings from this section implicitly, and the node
            // registers it for config-change notification. Deliberately not a `reactive.N` entry, so the route
            // coverage and orphan readers never see it, and not a `resource.N` one, so the deploy pre-flight never
            // demands the section.
            routesClass.onPresent(_ -> props.setProperty(JSON_SETTINGS_SECTION_KEY, JSON_SETTINGS_SECTION));
            // Write to META-INF/slice/{SliceName}.manifest
            var resourcePath = "META-INF/slice/" + sliceName + ".manifest";
            var resource = filer.createResource(StandardLocation.CLASS_OUTPUT, "", resourcePath);

            try (var writer = new OutputStreamWriter(resource.openOutputStream())) {
                writer.write(reproducibleText(props,
                                              "Slice manifest for " + sliceName + " - generated by slice-processor").getOrThrow("Failed to render slice manifest"));
            }

            return Result.unitResult();
        } catch (Exception e) {
            return Causes.cause("Failed to generate slice manifest: " + e.getClass()
                                                                         .getSimpleName()
                               + ": " + e.getMessage()).result();
        }
    }

    /// `Properties.store` stamps the wall-clock date; this text does not, so the same inputs produce the same bytes
    /// (reproducible jars, #1778): the comment, then the entries. Entry ORDER is the JDK's: since JDK 18
    /// (JDK-8231640) `store` writes entries sorted by key, so no sort is repeated here; `ManifestReproducibleTextTest`
    /// pins the ordering, so a runtime that stopped sorting fails there instead of silently making jars differ.
    static Result<String> reproducibleText(Properties props, String comment) {
        var writer = new java.io.StringWriter();

        return Result.lift(Causes::fromThrowable,
                           () -> props.store(writer, comment))
                     .map(_ -> withoutDate(writer.toString(),
                                           comment));
    }

    private static String withoutDate(String stored, String comment) {
        var entries = stored.lines().filter(line -> !line.startsWith("#")).toList();

        return "#" + comment + "\n" + String.join("\n", entries) + "\n";
    }

    private record ReactiveEntry(String category,
                                 String methodName,
                                 String config,
                                 Map<String, String> metadata,
                                 MethodModel method) {
        String addressKind() {
            return "subscription".equals(category)
                   ? "topic"
                   : "stream";
        }

        boolean carriesMessages() {
            return "subscription".equals(category) || "stream".equals(category);
        }

        Option<TypeMirror> messageType() {
            return switch (category) {
                case "subscription" -> Option.from(method.payloadParameters().stream().findFirst()).filter(_ -> method.hasSingleParam()).map(MethodModel.MethodParameterInfo::type);
                case "stream" -> method.streamConsumerEvent();
                default -> Option.none();
            };
        }
    }

    private void writeReactiveBindings(Properties props,
                                       SliceModel model,
                                       Map<String, ResolvedTopicConstant> topicBindings) {
        var allReactive = new ArrayList<ReactiveEntry>();
        // Direct methods
        for (var method : model.methods()) {
            for (var binding : method.reactive()) {
                allReactive.add(new ReactiveEntry(binding.category(),
                                                  method.name(),
                                                  binding.qualifier().configSection(),
                                                  extractMetadata(method, binding),
                                                  method));
            }
        }
        // Transitive methods
        for (var tm : model.transitiveReactiveMethods()) {
            for (var binding : tm.method().reactive()) {
                allReactive.add(new ReactiveEntry(binding.category(),
                                                  tm.qualifiedMethodName(),
                                                  binding.qualifier().configSection(),
                                                  extractMetadata(tm.method(), binding),
                                                  tm.method()));
            }
        }
        // Write properties
        props.setProperty("reactive.count",
                          String.valueOf(allReactive.size()));
        for (int i = 0; i < allReactive.size(); i++) {
            var entry = allReactive.get(i);
            var prefix = "reactive." + i + ".";

            props.setProperty(prefix + "category", entry.category());
            props.setProperty(prefix + "method", entry.methodName());
            writeTopicConfig(props, prefix, entry.config(), topicBindings);
            // Category-specific metadata
            entry.metadata().forEach((k, v) -> props.setProperty(prefix + k, v));
            if (entry.carriesMessages()) {
                writeMessageFormat(props, prefix, model, entry.addressKind(), entry.messageType());
            }
        }
    }

    /// Written for every topic and stream: the build does not know which topics are durable.
    private void writeMessageFormat(Properties props,
                                    String prefix,
                                    SliceModel model,
                                    String addressKind,
                                    Option<TypeMirror> messageType) {
        var address = addressKind + " '" + props.getProperty(prefix + "config", "") + "'";

        writeMessageFormat(props, prefix, messageFormats.format(model, address, messageType));
    }

    private static void writeMessageFormat(Properties props, String prefix, MessageFormat format) {
        props.setProperty(prefix + "format.fingerprint", format.fingerprint());
        props.setProperty(prefix + "format.lines", format.text());
    }

    /// Write the topic `config` and, for a typed-topic reference resolved to a single-source
    /// `Topic<T>` constant (#396), the derived `topicName`. For a typed topic the `config` written is
    /// the resolved topic name (so pub/sub orphan-matching and topic-address grammar validation
    /// operate on the name); legacy lowercase section configs are written verbatim.
    private static void writeTopicConfig(Properties props,
                                         String prefix,
                                         String configSection,
                                         Map<String, ResolvedTopicConstant> topicBindings) {
        var topicName = Option.option(topicBindings.get(configSection)).flatMap(ResolvedTopicConstant::topicName);

        props.setProperty(prefix + "config", topicName.or(configSection));
        topicName.onPresent(name -> props.setProperty(prefix + "topicName", name));
    }

    private Map<String, String> extractMetadata(MethodModel method, ReactiveMethodBinding binding) {
        var metadata = new LinkedHashMap<String, String>();

        switch (binding.category()) {
            case "subscription" -> {
                if (method.hasSingleParam()) {
                    metadata.put("messageType",
                                 getQualifiedTypeName(method.payloadParameters().getFirst().type()));
                }
                // #386 D5: additive marker for the context-carrying shape. Absent means the legacy
                // 1-arg subscriber, so an older runtime reading this manifest is unaffected.
                if (method.hasMessageContext()) {
                    metadata.put("context", "message");
                }
            }
            case "stream" -> {
                method.streamConsumerEventType().onPresent(et -> metadata.put("eventType", et));
                metadata.put("batch",
                             String.valueOf(method.isBatchStreamConsumer()));
            }
            case "config-update" -> {
                if (method.hasSingleParam()) {
                    metadata.put("paramType",
                                 getQualifiedTypeName(method.parameters().getFirst().type()));
                }
            }
            default -> {
            // scheduled, pg-notification, and custom categories have no extra metadata
            }
        }

        return metadata;
    }

    private List<String> collectImplClasses(SliceModel model, Option<String> routesClass) {
        var classes = new ArrayList<String>();
        // Original @Slice interface
        classes.add(model.qualifiedName());
        // Generated factory class
        classes.add(model.packageName() + "." + model.simpleName() + "Factory");
        // The adapter record of createSlice and the proxy records of the dependencies are declared INSIDE factory
        // methods. javac names a local class `Factory$<n>name`, a number unknown here, so no name declared from
        // source can match a class file; they ship as nested classes of the factory and are gated through its
        // bytecode references (#767).
        // For resource deps where the interface type differs from the resource type
        // (e.g., @PgSql persistence interfaces), include the interface and its generated factory
        for (var dep : model.dependencies()) {
            if (dep.isResource()) {
                dep.resourceQualifier()
                   .onPresent(qualifier -> {
                                  var resourceTypeName = qualifier.resourceType()
                                                                  .toString();

                                  if (!resourceTypeName.equals(dep.interfaceQualifiedName())) {
                                      classes.add(dep.interfaceQualifiedName());
                                      classes.add(dep.interfaceQualifiedName() + "Factory");
                                  }
                              });
            }
        }
        // Add Routes class if generated
        routesClass.onPresent(classes::add);

        return classes;
    }

    /// The first resource of each type and config section, in provisioning order.
    private static List<DependencyModel> oncePerSection(List<DependencyModel> provisioned) {
        var bySection = new LinkedHashMap<String, DependencyModel>();

        provisioned.forEach(dep -> dep.resourceQualifier()
                                      .onPresent(rq -> bySection.putIfAbsent(rq.resourceType()
                                                                            + "|" + rq.configSection(),
                                                                             dep)));

        return List.copyOf(bySection.values());
    }

    private static void writeResourceProperties(Properties props, String prefix, ResourceQualifierModel rq) {
        props.setProperty(prefix + "type", rq.resourceTypeSimpleName());
        props.setProperty(prefix + "config", rq.configSection());
    }

    private void writeRouteProperties(Properties props, RouteConfig config) {
        var routeEntries = new ArrayList<>(config.routes().entrySet());

        props.setProperty("routes.count",
                          String.valueOf(routeEntries.size()));
        for (int rtIndex = 0; rtIndex < routeEntries.size(); rtIndex++) {
            var rtPrefix = "route." + rtIndex + ".";
            var entry = routeEntries.get(rtIndex);
            var version = config.routeVersion(entry.getKey());

            props.setProperty(rtPrefix + "method",
                              entry.getValue().method());
            props.setProperty(rtPrefix + "path",
                              manifestRoutePath(config, entry.getKey(), entry.getValue()));
            props.setProperty(rtPrefix + "handler", entry.getKey());
            props.setProperty(rtPrefix + "version", String.valueOf(version));
            props.setProperty(rtPrefix + "security",
                              config.effectiveSecurity(entry.getKey()).toConfigString());
        }

        writeVersionProperties(props, config);
    }

    /// The route's mounted path for the manifest (consumed by the topology/visualization layer).
    /// Versioned routes (#198 §6.4) compose `{apiPrefix}/v{N}/{path}` — the same path mounted at
    /// registration time — so the manifest path stays identical to the pre-refactor baked form;
    /// unversioned routes compose `{prefix}/{path}`.
    private String manifestRoutePath(RouteConfig config, String handlerName, RouteDsl routeDsl) {
        var version = config.routeVersion(handlerName);

        if (version > 0) {
            return config.apiPrefix() + "/v" + version + routeDsl.pathTemplate();
        }

        return config.prefix()
                     .isEmpty()
               ? routeDsl.pathTemplate()
               : config.prefix() + routeDsl.pathTemplate();
    }

    /// Write the #198 versioning metadata to the manifest. Unversioned slices emit
    /// `versions.count = 0`. For versioned slices the version-agnostic `[api]` fields and per-version
    /// `deprecated`/`sunset`/`defaultIfMissing` metadata are persisted for later phases (header
    /// emission, version-registry endpoint).
    private void writeVersionProperties(Properties props, RouteConfig config) {
        props.setProperty("versions.count",
                          String.valueOf(config.versions().size()));
        if (config.versions().isEmpty()) {
            return;
        }

        props.setProperty("api.prefix", config.apiPrefix());
        props.setProperty("api.requireVersionHeader",
                          String.valueOf(config.requireVersionHeader()));
        var versions = new ArrayList<>(config.versions().values());

        for (int i = 0; i < versions.size(); i++) {
            var vPrefix = "version." + i + ".";
            var version = versions.get(i);

            props.setProperty(vPrefix + "number",
                              String.valueOf(version.version()));
            props.setProperty(vPrefix + "deprecated",
                              String.valueOf(version.deprecated()));
            props.setProperty(vPrefix + "defaultIfMissing",
                              String.valueOf(version.defaultIfMissing()));
            version.sunset().onPresent(sunset -> props.setProperty(vPrefix + "sunset", sunset));
        }
    }

    /// Request types the runtime is told to register codecs for. Driven by the PAYLOAD view so a
    /// context-carrying subscriber contributes its event type alone: `MessageContext` arrives inside
    /// the dispatcher's `ContextualEvent`, is never a request in its own right, and advertising it
    /// here would name a type the generated `codec()` deliberately does not register.
    private List<String> collectRequestTypes(SliceModel model) {
        return model.methods()
                    .stream()
                    .flatMap(m -> m.payloadParameters()
                                   .stream()
                                   .map(MethodModel.MethodParameterInfo::type))
                    .map(this::getQualifiedTypeName)
                    .filter(name -> !ProvidedTypes.isProvided(name))
                    .distinct()
                    .collect(Collectors.toList());
    }

    private List<String> collectResponseTypes(SliceModel model) {
        return model.methods()
                    .stream()
                    .map(MethodModel::responseType)
                    .map(this::getQualifiedTypeName)
                    .filter(name -> !ProvidedTypes.isProvided(name))
                    .distinct()
                    .collect(Collectors.toList());
    }

    private String getQualifiedTypeName(TypeMirror type) {
        if (type instanceof DeclaredType dt) {
            var element = dt.asElement();

            return element.toString();
        }

        return type.toString();
    }

    /// Collect all distinct stream event types from publishers, subscribers, and access resources.
    private List<String> collectStreamEventTypes(SliceModel model, List<DependencyModel> provisioned) {
        var types = new ArrayList<String>();
        // From StreamPublisher and StreamAccess parameters
        provisioned.stream()
                   .filter(DependencyModel::isStreamResource)
                   .flatMap(dep -> dep.streamEventType()
                                      .stream())
                   .forEach(types::add);
        // From stream subscription methods
        model.streamSubscriptionMethods()
             .stream()
             .flatMap(m -> m.streamConsumerEventType()
                            .stream())
             .forEach(types::add);

        return types.stream()
                    .filter(name -> !ProvidedTypes.isProvided(name))
                    .distinct()
                    .collect(Collectors.toList());
    }

    private String getArtifactIdFromEnv() {
        return options.getOrDefault("slice.artifactId", "unknown");
    }

    /// Convert PascalCase to kebab-case.
    /// Examples: OrderService -> order-service, PlaceOrder -> place-order
    private String toKebabCase(String pascalCase) {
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
}
