// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.validation;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import java.util.stream.Stream;

import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.deployment.validation.ConfigSectionPreflightValidator.SliceJar;
import org.pragmatica.aether.dht.EntityPartitionArc;
import org.pragmatica.aether.slice.ReplicationContext;
import org.pragmatica.aether.slice.ReplicationDeclaration;
import org.pragmatica.aether.slice.ReplicationFactors;
import org.pragmatica.aether.slice.ReplicationFactorsError;
import org.pragmatica.aether.slice.StreamConfig;
import org.pragmatica.aether.slice.blueprint.TopicAddressResolver;
import org.pragmatica.aether.slice.resource.ResourceAddress;
import org.pragmatica.aether.slice.topology.SliceTopology;
import org.pragmatica.aether.stream.topic.DurableTopicNames;
import org.pragmatica.config.ConfigurationProvider;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.parse.Number;

import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.some;


/// #1564: deploy-time replication validation for the two resource kinds declared in SLICE jars — durable entities
/// (`@ResourceQualifier(type = DurableEntity.class, ...)`) and durable topics published by a slice. Each section's
/// `replication_factor`/`confirmation_factor` is read from the view the slice loader would bind it from
/// ([ConfigSectionPreflightValidator#loaderView]) and resolved through [ReplicationContext#resolve] — the same
/// resolution the resource factories apply at activation — so a declaration activation would refuse fails the
/// deploy with its typed cause, and the warnings it raises reach the operator in the deploy response. Streams are
/// validated by [StreamResourceValidator] over the blueprint's own `resources.toml`.
///
/// #1728: a resolved declaration whose factors differ from the committed ones of one of the section's streams (an
/// entity's log; a topic's stream and its dead-letter stream) is refused by stream name. That comparison is advisory:
/// it reads the validating node's applied state, so a commit that state does not yet hold passes it. The guarantee is
/// the KV applier's, which refuses a config that changes the factors of a committed stream.
///
/// A section the view does not hold is not reported here: [ConfigSectionPreflightValidator] refuses it for an
/// entity, and an absent topic section provisions an ephemeral topic, which has no factors.
public sealed interface ReplicationPreflight {
    String DURABLE_ENTITY_TYPE = "DurableEntity";
    String DURABILITY_KEY = "durability";
    String DURABLE = "durable";
    String KEYSPACE_KEY = "keyspace";
    String TOPIC_NAME_KEY = "topic_name";

    /// The declaration's warnings, or the first refusal per section aggregated across the blueprint.
    static Result<List<StreamValidationWarning>> validate(List<SliceJar> sliceJars,
                                                          Option<ConfigurationProvider> nodeComposite,
                                                          ReplicationContext context,
                                                          Artifact blueprint,
                                                          Function<String, Option<StreamConfig>> committedRows) {
        var checks = sliceJars.stream()
                              .flatMap(sliceJar -> checkSliceJar(sliceJar,
                                                                 nodeComposite,
                                                                 context,
                                                                 blueprint,
                                                                 committedRows))
                              .toList();

        return Result.allOf(checks).map(perSection -> perSection.stream()
                                                                .flatMap(List::stream)
                                                                .toList());
    }

    private static Stream<Result<List<StreamValidationWarning>>> checkSliceJar(SliceJar sliceJar,
                                                                               Option<ConfigurationProvider> nodeComposite,
                                                                               ReplicationContext context,
                                                                               Artifact blueprint,
                                                                               Function<String, Option<StreamConfig>> committedRows) {
        return ConfigSectionPreflightValidator.bindingView(sliceJar, nodeComposite)
                                              .map(view -> sliceJar.topologies()
                                                                   .stream()
                                                                   .flatMap(topology -> declaredSections(topology,
                                                                                                         view,
                                                                                                         blueprint,
                                                                                                         sliceJar.artifact()))
                                                                   .map(section -> checkSection(section,
                                                                                                view,
                                                                                                context,
                                                                                                committedRows)))
                                              .or(Stream.empty());
    }

    /// Every durable-entity section and every durably published topic section the topology declares.
    private static Stream<DeclaredSection> declaredSections(SliceTopology topology,
                                                            ConfigurationProvider view,
                                                            Artifact blueprint,
                                                            Artifact slice) {
        var entities = topology.resources()
                               .stream()
                               .filter(resource -> DURABLE_ENTITY_TYPE.equals(resource.type()))
                               .map(resource -> new DeclaredSection(topology.sliceName(),
                                                                    "entity",
                                                                    resource.config(),
                                                                    entityStreams(view,
                                                                                  resource.config())));
        var topics = topology.publishes()
                             .stream()
                             .map(SliceTopology.TopicPub::config)
                             .filter(section -> isDurableTopic(view, section))
                             .map(section -> new DeclaredSection(topology.sliceName(),
                                                                 "durable topic",
                                                                 section,
                                                                 topicStreams(view, section, blueprint, slice)));

        return Stream.concat(entities, topics).distinct();
    }

    /// The log stream of an entity section, named as the entity log substrate names it.
    private static List<String> entityStreams(ConfigurationProvider view, String section) {
        return view.getString(section + "." + KEYSPACE_KEY)
                   .map(EntityPartitionArc::arcName)
                   .stream()
                   .toList();
    }

    /// The stream and the dead-letter stream of a durable topic section, named as publisher activation names them.
    private static List<String> topicStreams(ConfigurationProvider view,
                                             String section,
                                             Artifact blueprint,
                                             Artifact slice) {
        return view.getString(section + "." + TOPIC_NAME_KEY)
                   .flatMap(topic -> TopicAddressResolver.resolve(some(blueprint),
                                                                  slice,
                                                                  topic).option())
                   .map(ResourceAddress::asString)
                   .map(address -> List.of(DurableTopicNames.topicStream(address),
                                           DurableTopicNames.dlqStream(address)))
                   .or(List.of());
    }

    private static boolean isDurableTopic(ConfigurationProvider view, String section) {
        return view.getString(section + "." + DURABILITY_KEY)
                   .filter(value -> DURABLE.equalsIgnoreCase(value.trim()))
                   .isPresent();
    }

    private static Result<List<StreamValidationWarning>> checkSection(DeclaredSection section,
                                                                      ConfigurationProvider view,
                                                                      ReplicationContext context,
                                                                      Function<String, Option<StreamConfig>> committedRows) {
        return Result.all(declared(view,
                                   section.name(),
                                   ReplicationDeclaration.FACTOR_KEY),
                          declared(view,
                                   section.name(),
                                   ReplicationDeclaration.CONFIRMATION_KEY))
                     .map(ReplicationDeclaration::replicationDeclaration)
                     .flatMap(context::resolve)
                     .flatMap(resolved -> committedFactorsMatch(section.streams(),
                                                                resolved.factors(),
                                                                committedRows).map(_ -> resolved))
                     .mapError(cause -> new ReplicationPreflightFailure(section.slice(),
                                                                        section.kind(),
                                                                        section.name(),
                                                                        cause))
                     .map(resolved -> resolved.warnings()
                                              .stream()
                                              .map(warning -> StreamValidationWarning.streamValidationWarning("[" + section.name()
                                                                                                             + "]",
                                                                                                              warning.code(),
                                                                                                              warning.message(section.kind()
                                                                                                                             + " section '" + section.name()
                                                                                                                             + "' of slice " + section.slice(),
                                                                                                                              resolved.factors())))
                                              .toList());
    }

    /// Every stream of `streams` that is committed holds the declared factors; a stream with no committed row passes.
    private static Result<List<ReplicationFactors>> committedFactorsMatch(List<String> streams,
                                                                          ReplicationFactors declared,
                                                                          Function<String, Option<StreamConfig>> committedRows) {
        return Result.allOf(streams.stream()
                                   .flatMap(stream -> committedRows.apply(stream)
                                                                   .map(committed -> declared.sameAsCommitted("stream '" + stream
                                                                                                             + "'",
                                                                                                              committed.replication()))
                                                                   .stream())
                                   .toList());
    }

    private static Result<Option<Integer>> declared(ConfigurationProvider view, String section, String key) {
        return view.getString(section + "." + key)
                   .map(raw -> parsed(key,
                                      raw.trim()))
                   .or(Result.success(none()));
    }

    private static Result<Option<Integer>> parsed(String key, String raw) {
        return Number.parseInt(raw)
                     .map(value -> some(value))
                     .mapError(_ -> new ReplicationFactorsError.NotAnInteger(key, raw));
    }

    record DeclaredSection(String slice, String kind, String name, List<String> streams) {}

    /// A slice-jar section whose replication declaration the deploy refuses; `cause` is the typed
    /// [ReplicationFactorsError].
    record ReplicationPreflightFailure(String slice, String kind, String section, Cause cause) implements Cause {
        @Override
        public String message() {
            return "Slice " + slice + ": " + kind + " section [" + section + "] replication refused: " + cause.message();
        }

        @Override
        public String clientMessage() {
            return "Slice " + slice
                 + ": " + kind
                 + " section [" + section
                 + "] replication refused: " + cause.clientMessage();
        }
    }

    record unused() implements ReplicationPreflight {}
}
