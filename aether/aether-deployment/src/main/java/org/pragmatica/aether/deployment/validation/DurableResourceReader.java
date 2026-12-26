// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.validation;

import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.deployment.validation.ConfigSectionPreflightValidator.SliceJar;
import org.pragmatica.aether.resource.TopicConfig;
import org.pragmatica.aether.resource.TopicDurability;
import org.pragmatica.aether.slice.kvstore.AetherValue.BlueprintStreamBindingsValue.NamedAddress;
import org.pragmatica.aether.slice.kvstore.AetherValue.DurableResource;
import org.pragmatica.aether.slice.topology.SliceTopology;
import org.pragmatica.config.ConfigError;
import org.pragmatica.config.ConfigService;
import org.pragmatica.config.ConfigurationProvider;
import org.pragmatica.config.ProviderBasedConfigService;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;

import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.some;


/// #3919: the durable resources each slice jar of a blueprint uses, read at publish for the blueprint record: durable entities, projections,
/// streams (published, accessed or consumed) and durable topics (published or subscribed).
///
/// A topic is durable when the configuration of any slice jar of the blueprint says so, read from
/// [ConfigSectionPreflightValidator#bindingView], the view the slice loader binds that slice's sections from. Topics are matched on their
/// section, as [TopicTierPreflight] matches them.
///
/// A slice jar that could not be read (no manifest, or no view of its configuration) has no entry in the answer: what it uses is not known.
/// A slice jar that was read and uses no durable resource has an empty list. The lists are sorted, so equal declarations give equal lists.
public sealed interface DurableResourceReader {
    String ENTITY_TYPE = "DurableEntity";
    String PROJECTION_TYPE = "ProjectionRuntime";
    /// The address of a stream until [#withStreamAddresses] sets it, and of one the blueprint binds to no fixed address.
    String UNBOUND = "";

    Comparator<DurableResource> ORDER = Comparator.comparing(DurableResource::kind)
                                                  .thenComparing(DurableResource::section)
                                                  .thenComparing(DurableResource::address);

    /// The durable resources by artifact, the streams still [#UNBOUND].
    static Map<Artifact, List<DurableResource>> read(List<SliceJar> sliceJars,
                                                     Option<ConfigurationProvider> nodeComposite) {
        var readable = sliceJars.stream().flatMap(sliceJar -> readable(sliceJar, nodeComposite).stream()).toList();
        var blueprintTopics = readable.stream().flatMap(DurableResourceReader::durableTopics).toList();

        return readable.stream()
                       .collect(Collectors.toUnmodifiableMap(jar -> jar.sliceJar()
                                                                       .artifact(),
                                                             jar -> resourcesOf(jar, blueprintTopics),
                                                             (first, _) -> first));
    }

    /// `resources` with every stream at the address the blueprint binds its alias to.
    static Map<Artifact, List<DurableResource>> withStreamAddresses(Map<Artifact, List<DurableResource>> resources,
                                                                    List<NamedAddress> bindings) {
        return resources.entrySet()
                        .stream()
                        .collect(Collectors.toUnmodifiableMap(Map.Entry::getKey,
                                                              entry -> ordered(entry.getValue()
                                                                                    .stream()
                                                                                    .map(resource -> withStreamAddress(resource,
                                                                                                                       bindings)))));
    }

    private static DurableResource withStreamAddress(DurableResource resource, List<NamedAddress> bindings) {
        return DurableResource.STREAM.equals(resource.kind())
               ? DurableResource.durableResource(resource.kind(),
                                                 resource.section(),
                                                 boundAddress(resource.section(), bindings))
               : resource;
    }

    private static String boundAddress(String section, List<NamedAddress> bindings) {
        var alias = new SliceTopology.StreamUse(section).alias();

        return Option.from(bindings.stream().filter(binding -> binding.alias()
                                                                      .equals(alias)).findFirst())
                     .map(binding -> binding.address()
                                            .asString())
                     .or(UNBOUND);
    }

    private static Option<ReadableJar> readable(SliceJar sliceJar, Option<ConfigurationProvider> nodeComposite) {
        return some(sliceJar).filter(jar -> !jar.topologies()
                                                .isEmpty())
                   .flatMap(jar -> ConfigSectionPreflightValidator.bindingView(jar, nodeComposite))
                   .map(view -> ReadableJar.readableJar(sliceJar, view));
    }

    private static List<DurableResource> resourcesOf(ReadableJar jar, List<DurableResource> blueprintTopics) {
        var declared = jar.topologies().flatMap(DurableResourceReader::declaredResources);

        return ordered(Stream.concat(declared, topicsOf(jar, blueprintTopics)));
    }

    private static List<DurableResource> ordered(Stream<DurableResource> resources) {
        return resources.distinct()
                        .sorted(ORDER)
                        .toList();
    }

    /// Entities, projections and streams are durable by their kind.
    private static Stream<DurableResource> declaredResources(SliceTopology topology) {
        var resources = topology.resources().stream().flatMap(resource -> declaredResource(resource).stream());
        var streams = topology.streams()
                              .stream()
                              .map(stream -> DurableResource.durableResource(DurableResource.STREAM,
                                                                             stream.config(),
                                                                             UNBOUND));

        return Stream.concat(resources, streams);
    }

    private static Option<DurableResource> declaredResource(SliceTopology.ResourceDep resource) {
        return kindOf(resource.type()).map(kind -> DurableResource.durableResource(kind,
                                                                                   resource.config(),
                                                                                   resource.config()));
    }

    private static Option<String> kindOf(String resourceType) {
        return switch (simpleName(resourceType)) {
            case ENTITY_TYPE -> some(DurableResource.ENTITY);
            case PROJECTION_TYPE -> some(DurableResource.PROJECTION);
            default -> none();
        };
    }

    private static String simpleName(String type) {
        return type.substring(type.lastIndexOf('.') + 1);
    }

    /// The topic sections of the slice that are durable, at the address the slice's own configuration gives, or else the blueprint's first.
    private static Stream<DurableResource> topicsOf(ReadableJar jar, List<DurableResource> blueprintTopics) {
        var own = durableTopics(jar).toList();

        return jar.topicSections()
                  .flatMap(section -> topicAt(section, own).orElse(() -> topicAt(section, blueprintTopics))
                                             .stream());
    }

    private static Option<DurableResource> topicAt(String section, List<DurableResource> topics) {
        return Option.from(topics.stream().filter(topic -> topic.section()
                                                                .equals(section)).findFirst());
    }

    private static Stream<DurableResource> durableTopics(ReadableJar jar) {
        var config = ProviderBasedConfigService.providerBasedConfigService(jar.view());

        return jar.topicSections()
                  .flatMap(section -> durableTopic(section, config).stream());
    }

    private static Option<DurableResource> durableTopic(String section, ConfigService config) {
        return config.config(section, TopicConfig.class)
                     .fold(cause -> unboundTopic(section, cause),
                           topic -> boundTopic(section, topic));
    }

    private static Option<DurableResource> boundTopic(String section, TopicConfig topic) {
        return some(topic).filter(bound -> bound.durability() == TopicDurability.DURABLE)
                   .map(bound -> DurableResource.durableResource(DurableResource.TOPIC,
                                                                 section,
                                                                 bound.topicName()));
    }

    /// An absent section provisions an ephemeral topic. A section that does not bind is refused by [TopicSectionPreflight] before the record is
    /// written; read here it counts as durable.
    private static Option<DurableResource> unboundTopic(String section, Cause cause) {
        return switch (cause) {
            case ConfigError.SectionNotFound _ -> none();
            default -> some(DurableResource.durableResource(DurableResource.TOPIC, section, UNBOUND));
        };
    }

    /// A slice jar with the view its sections bind from.
    record ReadableJar(SliceJar sliceJar, ConfigurationProvider view) {
        static ReadableJar readableJar(SliceJar sliceJar, ConfigurationProvider view) {
            return new ReadableJar(sliceJar, view);
        }

        Stream<SliceTopology> topologies() {
            return sliceJar.topologies()
                           .stream();
        }

        Stream<String> topicSections() {
            return Stream.concat(topologies().flatMap(topology -> topology.publishes()
                                                                          .stream())
                                           .map(SliceTopology.TopicPub::config),
                                 topologies().flatMap(topology -> topology.subscribes()
                                                                          .stream())
                                           .map(SliceTopology.TopicSub::config))
                         .distinct();
        }
    }

    record unused() implements DurableResourceReader {}
}
