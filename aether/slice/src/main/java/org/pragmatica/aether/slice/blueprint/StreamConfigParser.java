// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.blueprint;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Comparator;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.pragmatica.aether.slice.ConsistencyMode;
import org.pragmatica.aether.slice.ConsumerConfig;
import org.pragmatica.aether.slice.ConsumerConfig.ErrorStrategy;
import org.pragmatica.aether.slice.ConsumerConfig.ProcessingMode;
import org.pragmatica.aether.slice.HotWindowDeclaration;
import org.pragmatica.aether.slice.ReadPreference;
import org.pragmatica.aether.slice.ReplicationDeclaration;
import org.pragmatica.aether.slice.ReplicationFactors;
import org.pragmatica.aether.slice.ReplicationWarning;
import org.pragmatica.aether.slice.RetentionDeclaration;
import org.pragmatica.aether.slice.RetentionDimensions;
import org.pragmatica.aether.slice.RetentionMode;
import org.pragmatica.aether.slice.RetentionPolicy;
import org.pragmatica.aether.slice.StreamCompression;
import org.pragmatica.aether.slice.StreamConfig;
import org.pragmatica.aether.slice.StreamDeclaration;
import org.pragmatica.aether.slice.TruncationDeclaration;
import org.pragmatica.aether.slice.TruncationPolicy;
import org.pragmatica.aether.slice.resource.ResourceAddress;
import org.pragmatica.aether.slice.stream.DeclarationBounds;
import org.pragmatica.aether.slice.stream.DeclarationBounds.Resolution;
import org.pragmatica.aether.slice.stream.DeclarationDefaults;
import org.pragmatica.aether.slice.stream.DeclarationWarning;
import org.pragmatica.aether.slice.stream.RingGeometry;
import org.pragmatica.aether.slice.stream.StreamEngineKey;
import org.pragmatica.aether.slice.stream.StreamResource;
import org.pragmatica.aether.slice.stream.StreamVersionSpec;
import org.pragmatica.config.toml.TomlDocument;
import org.pragmatica.config.toml.TomlParser;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Functions;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.Verify;
import org.pragmatica.lang.utils.Causes;

import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.option;
import static org.pragmatica.lang.Option.some;
import static org.pragmatica.lang.Result.success;
import static org.pragmatica.lang.Unit.unit;
import static org.pragmatica.lang.utils.Causes.cause;


@SuppressWarnings({"JBCT-SEQ-01", "JBCT-UTIL-02", "JBCT-ZONE-03"})
public interface StreamConfigParser {
    String STREAMS_PREFIX = "streams.";
    int DEFAULT_PARTITIONS = 4;
    /// The bounds a `time`/`size`/`compound` retention form gets for anything it does not declare (#1549).
    RetentionPolicy DEFAULTS = RetentionPolicy.retentionPolicy();
    /// Per spec §7/§10: the absolute per-stream partition ceiling, enforced at BUILD time (a blueprint
    /// declaring more partitions than this fails to build) and re-checked pre-commit at runtime
    /// (`StreamPartitionManager.createFreshStream`). A fixed absolute guard — NOT the RAM-derived cap. Spec
    /// §10 presents it as the tunable `[streams.limits] max_partitions_per_stream_ceiling` node-config key
    /// (future wiring); this is its default. Mirrors Pulsar's `maxNumPartitionsPerPartitionedTopic`.
    int MAX_PARTITIONS_PER_STREAM_CEILING = 1024;
    /// Per spec §11.1.1: when `version` is omitted on a producer-role declaration (or omitted with no
    /// explicit role — current parser-only assumption pending Wave 3 slice-binding role inference),
    /// default to `"1.0.0"`. The producer assumption is the safer default for the common case where
    /// the slice writes data.
    String DEFAULT_PRODUCER_VERSION = "1.0.0";
    /// Per spec §11.1.1: when `version` is omitted on an explicit consumer-role declaration, default
    /// to `"latest"`.
    String DEFAULT_CONSUMER_VERSION = StreamVersionSpec.LATEST_TOKEN;
    String ROLE_PRODUCER = "producer";
    String ROLE_CONSUMER = "consumer";
    /// Slice declares both producer and consumer bindings for the same stream alias (spec §11.1.2).
    /// Treated as producer for version-defaulting and the producer-rejects-latest rule.
    String ROLE_BOTH = "both";

    /// Parse `[streams.*]` sections into [StreamResource] declarations.
    ///
    /// Each section is either:
    ///  - [StreamResource.Owned] — internal declaration with optional `version` (defaulted per role
    ///    per spec §11.1.1) and optional config fields.
    ///  - [StreamResource.External] — reference with `source = "namespace:stream:version"`.
    ///
    /// `version` and `source` are mutually exclusive. When both are absent the section is treated as
    /// the spec §11.1 shortcut form and `version` is defaulted from `role` (or producer-assumed when
    /// `role` is also omitted, pending Wave 3 slice-binding inference).
    static Result<Map<String, StreamResource>> parseResources(String toml, ReplicationFactors defaults) {
        return parseResources(toml, Map.of(), defaults);
    }

    /// Parse `[streams.*]` sections with per-alias **inferred role hints** (spec §11.1.2).
    ///
    /// `roleHints` maps a stream alias (e.g., `orders`) to its inferred role (`producer`,
    /// `consumer`, `both`) — produced by the slice-processor from `StreamPublisher`/`StreamAccess`
    /// parameter bindings on the slice's factory method. When a `[streams.X]` section omits the
    /// explicit `role` field and `roleHints` carries an entry for `X`, the inferred role drives
    /// default version selection per §11.1.1 and the producer-with-latest rejection per §11.1.3.
    ///
    /// `roleHints` of `"both"` is treated as producer for the version-default rule (the safer
    /// choice — a stream the slice both writes and reads must pin) and the producer-rejects-latest
    /// rule applies on the producer side.
    ///
    /// Behaviourally identical to [#parseResources(String)] when `roleHints` is empty.
    static Result<Map<String, StreamResource>> parseResources(String toml,
                                                              Map<String, String> roleHints,
                                                              ReplicationFactors defaults) {
        return option(toml).filter(s -> !s.isBlank())
                     .map(t -> parseResourceToml(t, roleHints, defaults))
                     .or(success(Map.of()));
    }

    /// Aggregating variant: every per-section failure is collected via [Result#allOf] rather than
    /// short-circuiting at the first error. Used by [org.pragmatica.aether.deployment.validation.StreamResourceValidator]
    /// to satisfy spec §15.1.1 "all-failures aggregation" — operators see every error in one pass.
    ///
    /// Returns [Result#failure] carrying a [org.pragmatica.lang.utils.Causes.CompositeCause]
    /// when any section fails; [Result#success] with the parsed map otherwise.
    static Result<Map<String, StreamResource>> parseResourcesAggregating(String toml,
                                                                         Map<String, String> roleHints,
                                                                         ReplicationFactors defaults) {
        if (!Verify.Is.present(toml)) {
            return success(Map.of());
        }

        return TomlParser.parse(toml)
                         .mapError(err -> cause("Stream config parse error: " + err.message()))
                         .flatMap(doc -> aggregateStreamResources(doc, roleHints, defaults));
    }

    private static Result<Map<String, StreamResource>> aggregateStreamResources(TomlDocument doc,
                                                                                Map<String, String> roleHints,
                                                                                ReplicationFactors defaults) {
        return Result.allOf(parseSections(doc, roleHints, defaults).stream().map(StreamConfigParser::entryOf).toList()).map(StreamConfigParser::toOrderedMap);
    }

    /// #1336 — a `[streams.<alias>]` section the parser refused, with the alias the refusal is about, so the
    /// deploy can name the section without guessing it from the message; `cause` is the parser's own typed
    /// refusal ([StreamDeclarationError], [StreamSourceError], the address and version types' causes), from
    /// which the rule is derived. Only per-section outcomes are wrapped: a document that does not parse at
    /// all has no section and stays a bare cause.
    record RefusedSection(String alias, Cause cause) implements Cause {
        public static RefusedSection refusedSection(String alias, Cause cause) {
            return new RefusedSection(alias, cause);
        }

        @Override
        public String message() {
            return cause.message();
        }

        @Override
        public String clientMessage() {
            return cause.clientMessage();
        }
    }

    /// One top-level `[streams.X]` section's outcome, in document order — what [#aggregateStreamResources]
    /// folds and [#parseResourcesPartitioned] keeps apart.
    record ParsedSection(String alias, Result<StreamResource> outcome) {}

    private static List<ParsedSection> parseSections(TomlDocument doc,
                                                     Map<String, String> roleHints,
                                                     ReplicationFactors defaults) {
        var perSection = new ArrayList<ParsedSection>();

        for (var sectionName : doc.sectionNames()) {
            if (!isStreamSection(sectionName)) {
                continue;
            }

            var streamName = sectionName.substring(STREAMS_PREFIX.length());

            if (streamName.contains(".")) {
                continue;
            }

            perSection.add(new ParsedSection(streamName,
                                             parseStreamResource(doc, sectionName, streamName, roleHints, defaults)));
        }

        return perSection;
    }

    private static Result<Map.Entry<String, StreamResource>> entryOf(ParsedSection section) {
        return section.outcome()
                      .map(res -> Map.entry(section.alias(),
                                            res))
                      .mapError(cause -> RefusedSection.refusedSection(section.alias(),
                                                                       cause));
    }

    private static Stream<RefusedSection> refusalOf(ParsedSection section) {
        return section.outcome()
                      .fold(cause -> Stream.of(RefusedSection.refusedSection(section.alias(),
                                                                             cause)),
                            _ -> Stream.empty());
    }

    /// #1336 — the per-section outcomes [#parseResourcesAggregating] folds into one `Result`, kept apart:
    /// every section that parses is in `accepted`, every section that does not
    /// is in `rejected` as a [RefusedSection] naming its alias. The deploy path binds the accepted aliases and reports the
    /// rejected ones by name, instead of losing the valid declarations to the invalid one beside them.
    /// Only a document that does not parse at all is a failure — then no section has an outcome.
    record PartitionedStreamResources(Map<String, StreamResource> accepted, List<RefusedSection> rejected) {
        public PartitionedStreamResources {
            accepted = Map.copyOf(accepted);
            rejected = List.copyOf(rejected);
        }

        public static PartitionedStreamResources partitionedStreamResources(Map<String, StreamResource> accepted,
                                                                            List<RefusedSection> rejected) {
            return new PartitionedStreamResources(accepted, rejected);
        }
    }

    static Result<PartitionedStreamResources> parseResourcesPartitioned(String toml,
                                                                        Map<String, String> roleHints,
                                                                        ReplicationFactors defaults) {
        if (!Verify.Is.present(toml)) {
            return success(PartitionedStreamResources.partitionedStreamResources(Map.of(), List.of()));
        }

        return TomlParser.parse(toml)
                         .mapError(err -> cause("Stream config parse error: " + err.message()))
                         .map(doc -> partitionStreamResources(doc, roleHints, defaults));
    }

    private static PartitionedStreamResources partitionStreamResources(TomlDocument doc,
                                                                       Map<String, String> roleHints,
                                                                       ReplicationFactors defaults) {
        var perSection = parseSections(doc, roleHints, defaults);
        var accepted = toOrderedMap(perSection.stream().flatMap(section -> entryOf(section).stream()).toList());
        var rejected = perSection.stream().flatMap(StreamConfigParser::refusalOf).toList();

        return PartitionedStreamResources.partitionedStreamResources(accepted, rejected);
    }

    private static Map<String, StreamResource> toOrderedMap(List<Map.Entry<String, StreamResource>> entries) {
        var ordered = new LinkedHashMap<String, StreamResource>();

        entries.forEach(entry -> ordered.put(entry.getKey(), entry.getValue()));

        return Map.copyOf(ordered);
    }

    static Result<Map<String, ConsumerConfig>> parseConsumers(String toml, String streamName) {
        return option(toml).filter(s -> !s.isBlank())
                     .map(t -> parseConsumerToml(t, streamName))
                     .or(success(Map.of()));
    }

    private static Result<Map<String, StreamResource>> parseResourceToml(String toml,
                                                                         Map<String, String> roleHints,
                                                                         ReplicationFactors defaults) {
        return TomlParser.parse(toml)
                         .mapError(err -> cause("Stream config parse error: " + err.message()))
                         .flatMap(doc -> extractStreamResources(doc, roleHints, defaults));
    }

    private static Result<Map<String, StreamResource>> extractStreamResources(TomlDocument doc,
                                                                              Map<String, String> roleHints,
                                                                              ReplicationFactors defaults) {
        var result = new LinkedHashMap<String, StreamResource>();

        for (var sectionName : doc.sectionNames()) {
            if (!isStreamSection(sectionName)) {
                continue;
            }

            var streamName = sectionName.substring(STREAMS_PREFIX.length());

            if (streamName.contains(".")) {
                continue;
            }  // skip sub-sections like streams.x.consumers.y
            var parsed = parseStreamResource(doc, sectionName, streamName, roleHints, defaults);

            if (parsed.isFailure()) {
                return parsed.fold(Result::failure, _ -> success(Map.of()));
            }

            parsed.onSuccess(res -> result.put(streamName, res));
        }

        return success(Map.copyOf(result));
    }

    private static Result<StreamResource> parseStreamResource(TomlDocument doc,
                                                              String section,
                                                              String streamName,
                                                              Map<String, String> roleHints,
                                                              ReplicationFactors defaults) {
        return refuseTableArrays(doc, section, streamName).flatMap(_ -> parseDeclaredResource(doc,
                                                                                              section,
                                                                                              streamName,
                                                                                              roleHints,
                                                                                              defaults));
    }

    /// #3520: a `[[streams.<alias>.<name>]]` table array is read by no part of the stream parser, so it was accepted and
    /// ignored (a `[[streams.x.retention]]` declared nothing and nothing said so). Refused as malformed, naming the first
    /// one in sorted order; the [StreamSection] views never see table arrays, so this is the only place that can.
    private static Result<Unit> refuseTableArrays(TomlDocument doc, String section, String alias) {
        return Option.from(doc.tableArrayNames()
                              .stream()
                              .filter(name -> name.startsWith(section + "."))
                              .sorted()
                              .findFirst()).fold(() -> success(unit()),
                                                 name -> new StreamDeclarationError.TableArrayDeclared(alias, name).result());
    }

    private static Result<StreamResource> parseDeclaredResource(TomlDocument doc,
                                                                String section,
                                                                String streamName,
                                                                Map<String, String> roleHints,
                                                                ReplicationFactors defaults) {
        var sourceOpt = doc.getString(section, "source");
        var versionOpt = doc.getString(section, "version");
        var explicitRoleOpt = doc.getString(section, "role");
        var hintOpt = option(roleHints.get(streamName));
        var effectiveRoleOpt = explicitRoleOpt.isPresent()
                               ? explicitRoleOpt
                               : hintOpt;

        if (sourceOpt.isPresent() && versionOpt.isPresent()) {
            return new StreamDeclarationError.VersionAndSourceBothSet(streamName).result();
        }

        if (sourceOpt.isPresent()) {
            var declared = StreamSection.tomlSection(doc, section, streamName);

            return refuseUnknownKeys(declared).flatMap(_ -> refuseDashedConsumerSections(doc, streamName))
                                    .flatMap(_ -> refuseNotYetAvailable(declared))
                                    .flatMap(_ -> sourceOpt.fold(() -> missingStreamResource(streamName),
                                                                 source -> parseExternalResource(streamName,
                                                                                                 source,
                                                                                                 effectiveRoleOpt)));
        }
        // Spec §11.1.1: shortcut form — when `version` is omitted, default per role.
        // Producer (explicit, inferred from manifest, or absent → producer-assumed) → "1.0.0".
        // Consumer (explicit or inferred) → "latest". `both` inherits the producer default
        // (the safer pin since a producer-side write requires an exact triplet anyway).
        var resolvedVersion = versionOpt.or(defaultVersionForRole(effectiveRoleOpt));

        return parseOwnedResource(doc, section, streamName, resolvedVersion, effectiveRoleOpt, defaults);
    }

    private static String defaultVersionForRole(Option<String> roleOpt) {
        return roleOpt.map(String::trim)
                      .map(txt -> txt.toLowerCase(Locale.ROOT))
                      .filter(ROLE_CONSUMER::equals)
                      .map(_ -> DEFAULT_CONSUMER_VERSION)
                      .or(DEFAULT_PRODUCER_VERSION);
    }

    private static Result<StreamResource> missingStreamResource(String streamName) {
        return Causes.<Cause> cause("Stream resource '" + streamName
                                   + "' must specify either 'version' (owned) or 'source' (external)").result();
    }

    private static Result<StreamResource> parseExternalResource(String streamName,
                                                                String source,
                                                                Option<String> roleOpt) {
        return ResourceAddress.resourceAddress(source)
                              .flatMap(addr -> refuseReservedKind(streamName, source, addr))
                              .flatMap(addr -> refuseWritingRole(streamName, source, addr, roleOpt))
                              .map(addr -> StreamResource.external(streamName, addr));
    }

    /// #1282: an External source whose engine key carries a reserved stream-kind prefix is refused — see
    /// [StreamSourceError.ReservedKindSource]. A `system`-namespace source is exempt: it is a READ-ONLY reference to a
    /// stream the runtime already provisioned (#1338), and every write path into it is refused at the stream layer.
    private static Result<ResourceAddress> refuseReservedKind(String streamName, String source, ResourceAddress addr) {
        return Option.some(addr)
                     .filter(a -> !a.isSystem())
                     .flatMap(a -> StreamEngineKey.reservedKindPrefixOf(StreamEngineKey.engineKey(a)))
                     .map(prefix -> StreamSourceError.ReservedKindSource.FACTORY.apply(streamName, source, prefix).<ResourceAddress> result())
                     .or(() -> success(addr));
    }

    /// #1338: a `system` source is a READ-ONLY reference, so a role that writes (`producer`, `both`) is refused here with
    /// [StreamSourceError.SystemSourceNotConsumer] instead of at the first publish. An absent role is accepted: the gate at
    /// the stream layer refuses the write whatever the declaration says.
    private static Result<ResourceAddress> refuseWritingRole(String streamName,
                                                             String source,
                                                             ResourceAddress addr,
                                                             Option<String> roleOpt) {
        return Option.some(addr)
                     .filter(ResourceAddress::isSystem)
                     .flatMap(_ -> roleOpt.map(String::trim)
                                          .map(txt -> txt.toLowerCase(Locale.ROOT))
                                          .filter(StreamConfigParser::writes))
                     .map(role -> StreamSourceError.SystemSourceNotConsumer.FACTORY.apply(streamName, source, role).<ResourceAddress> result())
                     .or(() -> success(addr));
    }

    private static boolean writes(String role) {
        return ROLE_PRODUCER.equals(role) || ROLE_BOTH.equals(role);
    }

    private static Result<StreamResource> parseOwnedResource(TomlDocument doc,
                                                             String section,
                                                             String streamName,
                                                             String version,
                                                             Option<String> roleOpt,
                                                             ReplicationFactors defaults) {
        return StreamVersionSpec.streamVersionSpec(version)
                                .flatMap(spec -> rejectProducerLatest(streamName, spec, roleOpt))
                                .flatMap(spec -> buildOwnedResource(doc, section, streamName, spec, defaults));
    }

    private static Result<StreamResource> buildOwnedResource(TomlDocument doc,
                                                             String section,
                                                             String streamName,
                                                             StreamVersionSpec spec,
                                                             ReplicationFactors defaults) {
        return parseStreamConfig(StreamSection.tomlSection(doc, section, streamName), defaults).map(config -> StreamResource.owned(streamName,
                                                                                                                                   spec,
                                                                                                                                   config));
    }

    /// Spec §7/§10: a blueprint declaring more than [#MAX_PARTITIONS_PER_STREAM_CEILING] partitions for one
    /// stream is a build-time error (the create-time admission gate's parser half). Enforced through the same
    /// [Result] failure path as the replication-knob rejections; the runtime pre-commit check re-applies the
    /// ceiling on the committing node, and the cluster-wide aggregate guard (unknowable at build time) is
    /// applied there too.
    private static Result<StreamConfig> validatePartitionCeiling(String streamName, StreamConfig config) {
        if (config.partitions() > MAX_PARTITIONS_PER_STREAM_CEILING) {
            return new StreamDeclarationError.PartitionsOverCeiling(streamName,
                                                                    config.partitions(),
                                                                    MAX_PARTITIONS_PER_STREAM_CEILING).result();
        }

        return success(config);
    }

    /// Spec §11.1.3: producer with `version = "latest"` (explicit, after defaulting) is a build-time
    /// error. Producers must pin to an exact triplet for write determinism. The `both` role is
    /// treated as a producer here — it implies the slice writes, which mandates an exact pin.
    private static Result<StreamVersionSpec> rejectProducerLatest(String streamName,
                                                                  StreamVersionSpec spec,
                                                                  Option<String> roleOpt) {
        var producesEvents = roleOpt.map(String::trim)
                                    .map(txt -> txt.toLowerCase(Locale.ROOT))
                                    .filter(role -> ROLE_PRODUCER.equals(role) || ROLE_BOTH.equals(role))
                                    .isPresent();

        if (producesEvents && spec.isLatest()) {
            return new StreamDeclarationError.ProducerVersionLatest(streamName, roleOpt.or("producer")).result();
        }

        return success(spec);
    }

    private static Result<Map<String, ConsumerConfig>> parseConsumerToml(String toml, String streamName) {
        return TomlParser.parse(toml)
                         .mapError(err -> cause("Stream config parse error: " + err.message()))
                         .flatMap(doc -> typeChecked(doc,
                                                     extractConsumerConfigs(doc, streamName)));
    }

    /// #1455: the consumer keys (`batch-size`, `max-retries`) are the only typed reads in this parser; they
    /// answer Option and take a default for a present-but-wrong-typed value. The document records those
    /// reads and the parse refuses here, naming them. The stream-resource keys (`partitions`, `replicas`)
    /// are read through the stream declaration, which refuses a malformed value itself (#1336), so
    /// the resource entry points need no gate.
    private static <T> Result<T> typeChecked(TomlDocument doc, Result<T> parsed) {
        return parsed.flatMap(value -> doc.requireNoTypeMismatches()
                                          .mapError(err -> cause("Stream config parse error: " + err.message()))
                                          .map(_ -> value));
    }

    private static boolean isStreamSection(String sectionName) {
        return sectionName.startsWith(STREAMS_PREFIX) && sectionName.length() > STREAMS_PREFIX.length();
    }

    /// The ONE parse of a `[streams.<alias>]` section into a validated [StreamConfig] (#1549). Deploy
    /// validation calls it over the blueprint's `resources.toml` only; slice activation calls it over the
    /// slice's composite configuration provider ([StreamSection]) — resources plus the slice, node, KV and
    /// environment overlays — so the same rules and typed refusals apply at both, and a value an overlay
    /// contributes is validated at activation rather than at deploy. A key it does not read is refused
    /// ([StreamDeclarationError.UnknownStreamKeys]), and so is a malformed, overflowing or below-minimum
    /// value ([StreamValues]), before anything is defaulted.
    static Result<StreamConfig> parseStreamConfig(StreamSection section, ReplicationFactors defaults) {
        return parseStreamDeclaration(section, defaults).map(DeclaredStream::config);
    }

    /// [#parseStreamConfig] with the replication warnings the declaration raised (#1564): the section's
    /// `replication_factor`/`confirmation_factor` resolved against `defaults` through
    /// [ReplicationDeclaration#resolve], the single path from a stream declaration to its factors.
    static Result<DeclaredStream> parseStreamDeclaration(StreamSection section, ReplicationFactors defaults) {
        return refuseUnknownKeys(section).flatMap(StreamConfigParser::refuseConflictingModels)
                                .flatMap(valid -> parseStreamSection(valid, defaults))
                                .flatMap(declared -> validatePartitionCeiling(section.alias(),
                                                                              declared.config()).map(_ -> declared))
                                .flatMap(declared -> refuseNotYetAvailable(section).map(_ -> declared));
    }

    /// The T-146 gate: `truncation.policy = "until_consumed"` is refused, not stored, until release S3 lands the behaviour
    /// (no accept-and-ignore window), and `expected_ingress` is refused whatever its value until the footprint step (S5).
    /// It is the ONE gate of both branches of a `[streams.<alias>]` section: the owned branch runs it after every other
    /// refusal ([#parseStreamDeclaration]), so a section that is malformed in any other way reports that refusal first; the
    /// external (`source = ...`) branch runs it last too, after the unknown-key and dashed-consumer-section refusals
    /// ([#parseDeclaredResource]), because an external alias is never parsed into a [StreamConfig] but still carries these
    /// known keys. It reads the section by value (not by key listing), so a key supplied by any configuration layer counts,
    /// and it reads the policy as the parse does ([#declaredPolicy], one normalisation for the gate and the consumer), so
    /// `" Until_Consumed "` is refused like `until_consumed`; a policy value the parse cannot read is
    /// refused as malformed. S3 deletes its half of this method and its tripwire test; S5 deletes the `expected_ingress`
    /// half ([#EXPECTED_INGRESS_KEY]) and its tripwire.
    private static Result<StreamSection> refuseNotYetAvailable(StreamSection section) {
        return declaredPolicy(section).flatMap(policy -> refuseUntilConsumed(section, policy));
    }

    /// The `until_consumed` half of the gate, decided on the parsed [TruncationPolicy] ([#declaredPolicy], through
    /// [StreamValues#oneOf]), the value the consumer reads, never on the raw text.
    private static Result<StreamSection> refuseUntilConsumed(StreamSection section, Option<TruncationPolicy> policy) {
        return policy.filter(TruncationPolicy.UNTIL_CONSUMED::equals)
                     .isPresent()
               ? new StreamDeclarationError.NotYetAvailable(section.alias(), "truncation.policy", "S3").result()
               : refuseExpectedIngress(section);
    }

    /// `expected_ingress` is a plan input that the footprint step (S5) reads, so until then it is a known key that is refused
    /// whatever its value (`NotYetAvailable`), never accepted and ignored, and nothing is stored: the parse of its `<size>/s`
    /// value waits for that step.
    private static Result<StreamSection> refuseExpectedIngress(StreamSection section) {
        return section.string(EXPECTED_INGRESS_KEY)
                      .isPresent()
               ? new StreamDeclarationError.NotYetAvailable(section.alias(), EXPECTED_INGRESS_KEY, "S5").result()
               : success(section);
    }

    /// A parsed stream declaration: the config, its factors resolved, the replication warnings they raised and the
    /// declaration warnings the storage declaration raised (the hot-window clamp, `all` with `max_count`).
    record DeclaredStream(StreamConfig config,
                          List<ReplicationWarning> warnings,
                          List<DeclarationWarning> declarationWarnings) {
        public DeclaredStream {
            warnings = List.copyOf(warnings);
            declarationWarnings = List.copyOf(declarationWarnings);
        }

        public DeclaredStream(StreamConfig config, List<ReplicationWarning> warnings) {
            this(config, warnings, List.of());
        }
    }

    /// Deploy-time (#1564): the replication warnings of every owned `[streams.X]` section of `toml` that
    /// parses, by alias. Sections that fail to parse are reported by the parse itself, not here.
    static Map<String, List<ReplicationWarning>> replicationWarnings(String toml, ReplicationFactors defaults) {
        return ownedWarnings(toml, defaults, DeclaredStream::warnings);
    }

    /// Deploy-time (#3333, S2a1-6c): the declaration warnings (the hot-window clamp, `all` with `max_count`) of every owned
    /// `[streams.X]` section of `toml` that parses, by alias, as [#replicationWarnings] reports the replication ones.
    static Map<String, List<DeclarationWarning>> declarationWarnings(String toml, ReplicationFactors defaults) {
        return ownedWarnings(toml, defaults, DeclaredStream::declarationWarnings);
    }

    private static <W> Map<String, List<W>> ownedWarnings(String toml,
                                                          ReplicationFactors defaults,
                                                          Functions.Fn1<List<W>, DeclaredStream> warningsOf) {
        var warnings = new LinkedHashMap<String, List<W>>();

        TomlParser.parse(toml).onSuccess(doc -> doc.sectionNames()
                                                   .stream()
                                                   .filter(StreamConfigParser::isOwnedStreamSection)
                                                   .forEach(name -> ownedSectionWarnings(doc, name, defaults, warningsOf).filter(list -> !list.isEmpty())
                                                                                        .onPresent(list -> warnings.put(name.substring(STREAMS_PREFIX.length()),
                                                                                                                        list))));

        return Map.copyOf(warnings);
    }

    private static boolean isOwnedStreamSection(String sectionName) {
        return isStreamSection(sectionName) && !sectionName.substring(STREAMS_PREFIX.length())
                                                           .contains(".");
    }

    private static <W> Option<List<W>> ownedSectionWarnings(TomlDocument doc,
                                                            String sectionName,
                                                            ReplicationFactors defaults,
                                                            Functions.Fn1<List<W>, DeclaredStream> warningsOf) {
        return doc.getString(sectionName, "source")
                  .isPresent()
               ? Option.none()
               : parseStreamDeclaration(StreamSection.tomlSection(doc,
                                                                  sectionName,
                                                                  sectionName.substring(STREAMS_PREFIX.length())),
                                        defaults).option()
                                       .map(warningsOf);
    }

    /// The stream-level plan input of the footprint step (stream-storage-design 2.1 item 4): a known key, refused with
    /// [StreamDeclarationError.NotYetAvailable] until that step reads it ([#refuseExpectedIngress]).
    String EXPECTED_INGRESS_KEY = "expected_ingress";

    /// Every key [#parseStreamConfig] reads directly under `[streams.<alias>]`, including the keys the
    /// resource-level parse reads (`version`, `source`, `role`). Sub-sections are not keys of the section.
    List<String> STREAM_SECTION_KEYS = List.of("version",
                                               "source",
                                               "role",
                                               "partitions",
                                               "retention",
                                               "retention_value",
                                               "retention_mode",
                                               "max_age",
                                               "max_count",
                                               "max_bytes",
                                               "auto_offset_reset",
                                               "max_event_size",
                                               "consistency",
                                               ReplicationDeclaration.FACTOR_KEY,
                                               ReplicationDeclaration.CONFIRMATION_KEY,
                                               "compression",
                                               "encryption_key_id",
                                               EXPECTED_INGRESS_KEY);

    /// Every key [#parseDeclaration] reads from the `[retention]`, `[truncation]` and `[hot]` sub-sections of a stream
    /// (stream-storage-design 2.1), in the dotted form [StreamSection#keys] reports. `expected_ingress` is not one of
    /// them: it is a stream-level key ([#EXPECTED_INGRESS_KEY]) that no sub-section carries.
    List<String> DECLARATION_SECTION_KEYS = List.of("retention.max_age",
                                                    "retention.max_bytes",
                                                    "retention.max_count",
                                                    "retention.mode",
                                                    "truncation.policy",
                                                    "truncation.group_idle_expiry",
                                                    "hot.max_bytes",
                                                    "hot.max_count");

    /// The key every resource section may carry; the resource provider reads it, not this parser. Mirrors
    /// `HealthRequirement.KEY` (resource-api), which this module cannot see.
    String HEALTH_KEY = "health";

    /// Every key a stream section may carry, for the unknown-key refusal and its nearest-key suggestion.
    List<String> KNOWN_KEYS = Stream.of(STREAM_SECTION_KEYS,
                                        DECLARATION_SECTION_KEYS,
                                        List.of(HEALTH_KEY))
                                    .flatMap(List::stream)
                                    .toList();

    /// The sub-sections of the storage declaration model (stream-storage-design 2.1), whose keys [#DECLARATION_SECTION_KEYS]
    /// lists in dotted form.
    List<String> DECLARATION_TABLES = List.of("retention", "truncation", "hot");

    /// The keys of today's retention model in [#STREAM_SECTION_KEYS] (stream-storage-design 2.3). A section that carries one
    /// of them beside a [#DECLARATION_TABLES] sub-section is refused ([StreamDeclarationError.ConflictingDeclarationModels]).
    List<String> LEGACY_RETENTION_KEYS = List.of("retention",
                                                 "retention_value",
                                                 "retention_mode",
                                                 "max_age",
                                                 "max_count",
                                                 "max_bytes");

    /// The engine-key prefix of an entity keyspace log, one of [StreamEngineKey#RESERVED_KIND_PREFIXES].
    String ENTITY_KIND_PREFIX = "entity:";
    /// The name suffix of a dead-letter stream. Mirrors `DurableTopicNames.DLQ_SUFFIX` (aether-stream), which this module
    /// cannot see, as [StreamEngineKey#RESERVED_KIND_PREFIXES] mirrors the kind prefixes.
    String DLQ_SUFFIX = ".dlq";

    /// Every key read from a `[streams.<alias>.consumers.<group>]` section. Snake_case like the stream keys; the dashed
    /// spelling of one of them is refused ([#refuseDashedConsumerKeys]) rather than ignored, which would default it.
    List<String> CONSUMER_SECTION_KEYS = List.of("processing",
                                                 "checkpoint_interval",
                                                 "batch_size",
                                                 "on_failure",
                                                 "max_retries",
                                                 "dead_letter",
                                                 "read_preference",
                                                 "auto_offset_reset");

    /// The keys of [#STREAM_SECTION_KEYS] whose values are integers.
    List<String> INTEGER_KEYS = List.of("partitions",
                                        ReplicationDeclaration.FACTOR_KEY,
                                        ReplicationDeclaration.CONFIRMATION_KEY);

    /// #1564 removed the stream replication keys without aliases (pre-GA); a section still using one is refused
    /// as unknown, naming its replacement.
    Map<String, String> RENAMED_KEYS = Map.of("replicas",
                                              ReplicationDeclaration.FACTOR_KEY,
                                              "min-sync-replicas",
                                              ReplicationDeclaration.CONFIRMATION_KEY,
                                              "min_sync_replicas",
                                              ReplicationDeclaration.CONFIRMATION_KEY);

    private static Result<StreamSection> refuseUnknownKeys(StreamSection section) {
        var unknown = section.keys().stream().filter(key -> !KNOWN_KEYS.contains(key)).sorted().toList();

        return unknown.isEmpty()
               ? success(section)
               : new StreamDeclarationError.UnknownStreamKeys(section.alias(), unknown, nearestKeys(unknown)).result();
    }

    /// T-163: a section that declares the storage model and today's retention model at once is refused, naming one key of
    /// each, before either is read. It runs after the unknown-key refusal, so both keys it names are keys this parser knows.
    private static Result<StreamSection> refuseConflictingModels(StreamSection section) {
        return Option.all(declarationModelKey(section),
                          legacyRetentionKey(section))
                     .map((newKey, oldKey) -> new StreamDeclarationError.ConflictingDeclarationModels(section.alias(),
                                                                                                      newKey,
                                                                                                      oldKey).<StreamSection> result())
                     .or(() -> success(section));
    }

    /// The first declaration-model key of the section in sorted order. An empty sub-section declares nothing
    /// ([StreamSection#hasTable]), so it never conflicts.
    private static Option<String> declarationModelKey(StreamSection section) {
        return Option.from(section.keys().stream().filter(StreamConfigParser::isDeclarationKey).sorted().findFirst());
    }

    private static boolean isDeclarationKey(String key) {
        return DECLARATION_TABLES.stream().anyMatch(table -> key.startsWith(table + "."));
    }

    private static Option<String> legacyRetentionKey(StreamSection section) {
        var keys = section.keys();

        return Option.from(LEGACY_RETENTION_KEYS.stream().filter(keys::contains).findFirst());
    }

    private static Map<String, String> nearestKeys(List<String> unknown) {
        var suggestions = new LinkedHashMap<String, String>();

        unknown.forEach(key -> suggestions.put(key, nearestKey(key)));

        return suggestions;
    }

    /// The known key a stray key most plausibly meant: identical once `-` is read as `_` (a dashed spelling, refused
    /// since stream keys are snake_case), else the closest by edit distance within `max(3, length / 2)`; empty when
    /// nothing is close.
    private static String nearestKey(String key) {
        if (RENAMED_KEYS.containsKey(key)) {
            return RENAMED_KEYS.get(key);
        }

        var snake = key.replace('-', '_');

        if (KNOWN_KEYS.contains(snake)) {
            return snake;
        }

        var threshold = Math.max(3, key.length() / 2);

        return KNOWN_KEYS.stream()
                         .filter(known -> editDistance(snake, known) <= threshold)
                         .min(Comparator.comparingInt(known -> editDistance(snake, known)))
                         .orElse("");
    }

    private static int editDistance(String a, String b) {
        var previous = new int[b.length() + 1];
        var current = new int[b.length() + 1];

        for (int j = 0; j <= b.length(); j++) {
            previous[j] = j;
        }

        for (int i = 1; i <= a.length(); i++) {
            current[0] = i;
            for (int j = 1; j <= b.length(); j++) {
                var cost = a.charAt(i - 1) == b.charAt(j - 1)
                           ? 0
                           : 1;

                current[j] = Math.min(Math.min(current[j - 1] + 1, previous[j] + 1), previous[j - 1] + cost);
            }

            var swap = previous;

            previous = current;
            current = swap;
        }

        return previous[b.length()];
    }

    /// Every value is read into a typed [Result] first — [StreamValues] refuses a malformed, overflowing or
    /// out-of-range value instead of throwing or defaulting — and the config is built only from values that
    /// all parsed. The first refusal in key order is the section's cause (one typed cause, never a composite).
    private static Result<DeclaredStream> parseStreamSection(StreamSection section, ReplicationFactors defaults) {
        var alias = section.alias();
        var partitions = section.integer("partitions")
                                .flatMap(value -> positive(alias, "partitions", value))
                                .map(value -> value.or(DEFAULT_PARTITIONS));
        var factor = section.integer(ReplicationDeclaration.FACTOR_KEY);
        var confirmation = section.integer(ReplicationDeclaration.CONFIRMATION_KEY);
        var maxEventSize = optionalLong(section,
                                        "max_event_size",
                                        StreamValues::size,
                                        StreamConfig.DEFAULT.maxEventSizeBytes()).flatMap(size -> fitsOneFrame(section,
                                                                                                               size));
        var consistency = optionalEnum(section, "consistency", List.of("eventual", "strong"), "eventual");
        var compression = optionalEnum(section, "compression", List.of("none", "lz4", "zstd"), "none");
        var retention = parseRetention(section);
        var storageDeclaration = Result.all(partitions, maxEventSize).flatMap((count, size) -> parseCheckedDeclaration(section,
                                                                                                                       count,
                                                                                                                       size));

        return firstFailure(List.of(partitions,
                                    factor,
                                    confirmation,
                                    maxEventSize,
                                    consistency,
                                    compression,
                                    retention,
                                    storageDeclaration)).map(failure -> failure.<DeclaredStream> map(_ -> new DeclaredStream(StreamConfig.DEFAULT,
                                                                                                                             List.of())))
                           .or(() -> Result.all(factor, confirmation)
                                           .map(ReplicationDeclaration::replicationDeclaration)
                                           .flatMap(declaration -> declaration.resolve(defaults))
                                           .mapError(cause -> new StreamDeclarationError.ReplicationRefused(alias, cause))
                                           .flatMap(resolved -> Result.all(assemble(section,
                                                                                    partitions,
                                                                                    retention,
                                                                                    maxEventSize,
                                                                                    consistency,
                                                                                    resolved.factors(),
                                                                                    compression,
                                                                                    storageDeclaration.map(Resolution::declaration)),
                                                                           storageDeclaration.map(Resolution::warnings))
                                                                      .map((config, declarationWarnings) -> new DeclaredStream(config,
                                                                                                                               resolved.warnings(),
                                                                                                                               declarationWarnings))));
    }

    private static Result<StreamConfig> assemble(StreamSection section,
                                                 Result<Integer> partitions,
                                                 Result<RetentionPolicy> retention,
                                                 Result<Long> maxEventSize,
                                                 Result<String> consistency,
                                                 ReplicationFactors factors,
                                                 Result<String> compression,
                                                 Result<StreamDeclaration> declaration) {
        return Result.all(partitions, retention, maxEventSize, consistency, compression, declaration).map((p, r, size, mode, codec, declared) -> StreamConfig.streamConfig(section.alias(),
                                                                                                                                                                           p,
                                                                                                                                                                           r,
                                                                                                                                                                           section.string("auto_offset_reset")
                                                                                                                                                                                  .or("earliest"),
                                                                                                                                                                           size,
                                                                                                                                                                           parseConsistencyMode(mode),
                                                                                                                                                                           factors.replicationFactor(),
                                                                                                                                                                           factors.confirmationFactor(),
                                                                                                                                                                           parseCompression(codec),
                                                                                                                                                                           section.string("encryption_key_id"))
                                                                                                                                                             .withDeclaration(declared));
    }

    private static Option<Result<?>> firstFailure(List<Result<?>> results) {
        return Option.from(results.stream().filter(Result::isFailure).findFirst());
    }

    private static Result<Option<Integer>> positive(String alias, String key, Option<Integer> value) {
        return value.filter(present -> present < 1)
                    .map(present -> new StreamDeclarationError.ValueOutOfRange(alias,
                                                                               key,
                                                                               String.valueOf(present),
                                                                               1).<Option<Integer>> result())
                    .or(success(value));
    }

    /// #1937: one event travels alone in one replication or catch-up frame, so a `max_event_size` above what a frame can carry
    /// is refused here, at config validation, rather than at the first oversized event ([StreamEventLimits]).
    private static Result<Long> fitsOneFrame(StreamSection section, long size) {
        return size <= StreamEventLimits.MAX_EVENT_SIZE_BYTES
               ? success(size)
               : new StreamDeclarationError.ValueAboveMaximum(section.alias(),
                                                              "max_event_size",
                                                              section.string("max_event_size").or(String.valueOf(size)),
                                                              StreamEventLimits.MAX_EVENT_SIZE_BYTES).result();
    }

    private static Result<Long> optionalLong(StreamSection section,
                                             String key,
                                             Functions.Fn3<Result<Long>, String, String, String> parser,
                                             long defaultValue) {
        return section.string(key)
                      .map(raw -> parser.apply(section.alias(),
                                               key,
                                               raw))
                      .or(success(defaultValue));
    }

    private static Result<String> optionalEnum(StreamSection section,
                                               String key,
                                               List<String> allowed,
                                               String defaultValue) {
        return section.string(key)
                      .map(raw -> StreamValues.oneOf(section.alias(),
                                                     key,
                                                     raw,
                                                     allowed))
                      .or(success(defaultValue));
    }

    /// #1549: `time`, `size` and `compound` leave every bound they do not declare at the RetentionPolicy
    /// DEFAULT, never Long.MAX_VALUE. The ring's index is sized from the count, and an unbounded count cannot
    /// be allocated (stream creation threw once these forms first reached the runtime); the byte and age
    /// bounds follow the same rule so an undeclared bound means the default, uniformly. Under the default
    /// mode (ANY) eviction happens at whichever limit is hit first. `count` keeps its unbounded byte/age
    /// bounds: its count already sizes the ring. Every declared value is typed-refused when malformed,
    /// overflowing or below 1, as is an unknown `retention` or `retention_mode` spelling.
    private static Result<RetentionPolicy> parseRetention(StreamSection section) {
        var type = optionalEnum(section, "retention", List.of("count", "time", "size", "compound"), "count");
        var mode = optionalEnum(section, "retention_mode", List.of("any", "all"), "any").map(StreamConfigParser::parseRetentionMode);

        return type.flatMap(retentionType -> retentionWithMode(section, retentionType, mode))
                   .map(policy -> policy.withDeclared(declaredDimensions(section)));
    }

    /// What the section DECLARES (#2201 Q6 = B, know 59dfb9e86c), which is what the sealed tier bounds: `count` declares
    /// the count, `time` the age, `size` the bytes, and `compound` each of `max_count`, `max_bytes` and `max_age` it names.
    /// A section with no `retention` key declares nothing: it is parsed as `count` so the ring is sized as before, but the
    /// default does not become a declaration, and its sealed tier keeps the node default age.
    private static RetentionDimensions declaredDimensions(StreamSection section) {
        return section.string("retention")
                      .map(type -> switch (type) {
                               case "count" -> RetentionDimensions.COUNT;
                               case "time" -> RetentionDimensions.AGE;
                               case "size" -> RetentionDimensions.BYTES;
                               default -> RetentionDimensions.retentionDimensions(section.string("max_count").isPresent(),
                                                                                  section.string("max_bytes").isPresent(),
                                                                                  section.string("max_age").isPresent());
                           })
                      .or(RetentionDimensions.NONE);
    }

    /// Sequential, not `Result.all`: a refused spelling stays its own typed cause instead of a composite.
    private static Result<RetentionPolicy> retentionWithMode(StreamSection section,
                                                             String type,
                                                             Result<RetentionMode> mode) {
        return mode.flatMap(retentionMode -> retentionOf(section, type, retentionMode));
    }

    private static Result<RetentionPolicy> retentionOf(StreamSection section, String type, RetentionMode mode) {
        return switch (type) {
            case "compound" -> compoundRetention(section, mode);
            case "time" -> optionalLong(section, "retention_value", StreamValues::duration, DEFAULTS.maxAgeMs()).map(ageMs -> RetentionPolicy.retentionPolicy(DEFAULTS.maxCount(),
                                                                                                                                                              DEFAULTS.maxBytes(),
                                                                                                                                                              ageMs,
                                                                                                                                                              mode));
            case "size" -> optionalLong(section, "retention_value", StreamValues::size, DEFAULTS.maxBytes()).map(bytes -> RetentionPolicy.retentionPolicy(DEFAULTS.maxCount(),
                                                                                                                                                          bytes,
                                                                                                                                                          DEFAULTS.maxAgeMs(),
                                                                                                                                                          mode));
            default -> optionalLong(section, "retention_value", StreamValues::count, DEFAULTS.maxCount()).map(count -> RetentionPolicy.retentionPolicy(count,
                                                                                                                                                       Long.MAX_VALUE,
                                                                                                                                                       Long.MAX_VALUE,
                                                                                                                                                       mode));
        };
    }

    private static Result<RetentionPolicy> compoundRetention(StreamSection section, RetentionMode mode) {
        var maxCount = optionalLong(section, "max_count", StreamValues::count, DEFAULTS.maxCount());
        var maxBytes = optionalLong(section, "max_bytes", StreamValues::size, DEFAULTS.maxBytes());
        var maxAge = optionalLong(section, "max_age", StreamValues::duration, DEFAULTS.maxAgeMs());

        return firstFailure(List.of(maxCount, maxBytes, maxAge)).map(failure -> failure.<RetentionPolicy> map(_ -> DEFAULTS))
                           .or(() -> compoundPolicy(maxCount, maxBytes, maxAge, mode));
    }

    private static Result<RetentionPolicy> compoundPolicy(Result<Long> maxCount,
                                                          Result<Long> maxBytes,
                                                          Result<Long> maxAge,
                                                          RetentionMode mode) {
        return Result.all(maxCount, maxBytes, maxAge).map((count, bytes, age) -> RetentionPolicy.retentionPolicy(count,
                                                                                                                 bytes,
                                                                                                                 age,
                                                                                                                 mode));
    }

    /// The stream's storage declaration (`[retention]`, `[truncation]`, `[hot]`), resolved against [DeclarationDefaults] and
    /// stored as `Some(resolved)` (#3333): the later steps read the parsed value, never the defaults again. A section that
    /// declares no `[retention]` block takes the default bounds; a block takes exactly what it declares (a bound it does not
    /// name stays absent) plus the default `mode`. `[hot]` resolves each key it does not name, `[truncation]` its `policy`.
    /// The first refusal in key order is the cause, as for the rest of the section.
    private static Result<StreamDeclaration> parseDeclaration(StreamSection section,
                                                              int partitions,
                                                              long maxEventSize) {
        var retention = parseRetentionDeclaration(section, partitions, maxEventSize);
        var truncation = parseTruncationDeclaration(section);
        var hot = parseHotDeclaration(section, maxEventSize);

        return firstRefusalOr(List.of(retention, truncation, hot),
                              () -> Result.all(retention, truncation, hot).map((r, t, h) -> StreamDeclaration.streamDeclaration(some(r),
                                                                                                                                some(t),
                                                                                                                                some(h),
                                                                                                                                none())));
    }

    /// [#parseDeclaration], then the shape refusals, then the floors ([#refuseBelowBounds]): the first failure is the cause, so
    /// a section malformed in another way reports that refusal first, and a well-formed `until_consumed` block with a low
    /// `[hot]` reports the floor before the T-146 gate ([#refuseNotYetAvailable]) runs. The refusals run on the declared values;
    /// the clamp and its warnings come last ([DeclarationBounds#resolve]), so nothing is clamped that a refusal would have named.
    private static Result<Resolution> parseCheckedDeclaration(StreamSection section,
                                                              int partitions,
                                                              long maxEventSize) {
        return parseDeclaration(section, partitions, maxEventSize).flatMap(declared -> refuseTruncationShape(section.alias(),
                                                                                                             declared))
                               .flatMap(declared -> refuseBelowBounds(section.alias(),
                                                                      partitions,
                                                                      maxEventSize,
                                                                      declared))
                               .map(declared -> DeclarationBounds.resolve(section.alias(),
                                                                          declared,
                                                                          partitions,
                                                                          maxEventSize));
    }

    /// The resolved declaration against the seal and ring floors (stream-storage-design 2.2), on the values the stream will run
    /// with (a default counts as a value): the hot window against the seal runs, then against `max_event_size`, then the
    /// retention share, then `hot.max_count` against the ring's index capacity. Refuses, never clamps ([DeclarationBounds#resolve] clamps after it).
    private static Result<StreamDeclaration> refuseBelowBounds(String alias,
                                                               int partitions,
                                                               long maxEventSize,
                                                               StreamDeclaration declared) {
        return hotWindowRefusal(alias,
                                declared.hot(),
                                maxEventSize).orElse(() -> retentionShareRefusal(alias,
                                                                                 declared.retention(),
                                                                                 partitions,
                                                                                 maxEventSize))
                               .orElse(() -> unindexableRefusal(alias,
                                                                declared.hot(),
                                                                maxEventSize))
                               .fold(() -> success(declared),
                                     Cause::result);
    }

    private static Option<Cause> hotWindowRefusal(String alias, Option<HotWindowDeclaration> hot, long maxEventSize) {
        return hot.flatMap(window -> hotFloors(alias, window, maxEventSize));
    }

    private static Option<Cause> hotFloors(String alias, HotWindowDeclaration window, long maxEventSize) {
        return belowSealRuns(alias, window).orElse(() -> belowMaxEvent(alias, window, maxEventSize));
    }

    private static Option<Cause> belowSealRuns(String alias, HotWindowDeclaration window) {
        return window.maxBytes()
                     .filter(bytes -> bytes < DeclarationBounds.minHotBytes())
                     .<Cause> map(bytes -> new StreamDeclarationError.HotWindowBelowSealRuns(alias,
                                                                                             "hot.max_bytes",
                                                                                             bytes,
                                                                                             DeclarationBounds.minHotBytes()))
                     .orElse(() -> countBelowSealRuns(alias, window));
    }

    private static Option<Cause> countBelowSealRuns(String alias, HotWindowDeclaration window) {
        return window.maxCount()
                     .filter(count -> count < DeclarationBounds.minHotCount())
                     .<Cause> map(count -> new StreamDeclarationError.HotWindowBelowSealRuns(alias,
                                                                                             "hot.max_count",
                                                                                             count,
                                                                                             DeclarationBounds.minHotCount()));
    }

    private static Option<Cause> belowMaxEvent(String alias, HotWindowDeclaration window, long maxEventSize) {
        return window.maxBytes()
                     .filter(bytes -> bytes < maxEventSize)
                     .map(bytes -> new StreamDeclarationError.HotWindowBelowMaxEvent(alias, bytes, maxEventSize));
    }

    private static Option<Cause> retentionShareRefusal(String alias,
                                                       Option<RetentionDeclaration> retention,
                                                       int partitions,
                                                       long maxEventSize) {
        return retention.flatMap(declared -> DeclarationBounds.shareRefusal(declared, partitions, maxEventSize))
                        .map(refusal -> new StreamDeclarationError.RetentionShareTooSmall(alias,
                                                                                          refusal.arm(),
                                                                                          refusal.setBy(),
                                                                                          refusal.share(),
                                                                                          refusal.minimum(),
                                                                                          refusal.smallestValid()));
    }

    /// Only `hot.max_count` is checked, against the capacity of the first region of `hot.max_bytes`: a `[retention]`
    /// `max_count` no longer sizes the ring, and `StreamPartitionManager` keeps its own check as the second line.
    private static Option<Cause> unindexableRefusal(String alias, Option<HotWindowDeclaration> hot, long maxEventSize) {
        return hot.flatMap(window -> unindexableIn(alias, window, maxEventSize));
    }

    private static Option<Cause> unindexableIn(String alias, HotWindowDeclaration window, long maxEventSize) {
        return Option.all(window.maxBytes(),
                          window.maxCount())
                     .flatMap((bytes, count) -> unindexable(alias, bytes, count, maxEventSize));
    }

    private static Option<Cause> unindexable(String alias, long hotBytes, long hotCount, long maxEventSize) {
        var capacity = RingGeometry.maxCapacity(RingGeometry.firstSegmentBytes(hotBytes, maxEventSize));

        return hotCount > capacity
               ? Option.<Cause> some(new StreamDeclarationError.RetentionCountUnindexable(alias, hotCount, capacity))
               : none();
    }

    /// The first refusal of `parts`, else `parsed`: the typed cause of one key, never a composite of several.
    private static <T> Result<T> firstRefusalOr(List<Result<?>> parts, Supplier<Result<T>> parsed) {
        return firstFailure(parts).map(failure -> failure.<T> flatMap(_ -> parsed.get()))
                           .or(parsed);
    }

    private static Result<RetentionDeclaration> parseRetentionDeclaration(StreamSection section,
                                                                          int partitions,
                                                                          long maxEventSize) {
        return section.hasTable("retention")
               ? declaredRetention(section, maxEventSize)
               : success(defaultRetention(partitions));
    }

    private static RetentionDeclaration defaultRetention(int partitions) {
        return RetentionDeclaration.retentionDeclaration(some(DeclarationDefaults.DEFAULT_MAX_AGE_MS),
                                                         some(DeclarationDefaults.defaultMaxBytes(partitions)),
                                                         none(),
                                                         some(DeclarationDefaults.DEFAULT_MODE));
    }

    private static Result<RetentionDeclaration> declaredRetention(StreamSection section, long maxEventSize) {
        var maxAge = declaredValue(section, "retention.max_age", StreamValues::duration);
        var maxBytes = declaredValue(section, "retention.max_bytes", StreamValues::size);
        var maxCount = declaredValue(section, "retention.max_count", StreamValues::count);
        var mode = declaredMode(section);

        return firstRefusalOr(List.of(maxAge, maxBytes, maxCount, mode),
                              () -> Result.all(maxAge, maxBytes, maxCount, mode)
                                          .map((age, bytes, count, named) -> RetentionDeclaration.retentionDeclaration(age,
                                                                                                                       bytes,
                                                                                                                       count,
                                                                                                                       some(named.or(DeclarationDefaults.DEFAULT_MODE))))
                                          .flatMap(declared -> boundedRetention(section.alias(),
                                                                                maxEventSize,
                                                                                declared)));
    }

    /// A block that names no bound is refused, and so is a `max_count` with no `max_bytes` (a `max_count` beside only a
    /// `max_age` is not enough: stream-storage-design 2.2 row "`max_count` with no `max_bytes`").
    private static Result<RetentionDeclaration> boundedRetention(String alias,
                                                                 long maxEventSize,
                                                                 RetentionDeclaration declared) {
        return declared.maxAgeMs()
                       .isEmpty() && declared.maxBytes()
                                             .isEmpty() && declared.maxCount()
                                                                   .isEmpty()
               ? new StreamDeclarationError.RetentionUndeclared(alias).result()
               : refuseCountOnly(alias, maxEventSize, declared);
    }

    private static Result<RetentionDeclaration> refuseCountOnly(String alias,
                                                                long maxEventSize,
                                                                RetentionDeclaration declared) {
        return declared.maxBytes()
                       .isEmpty()
               ? declared.maxCount()
                         .<Result<RetentionDeclaration>> map(count -> new StreamDeclarationError.RetentionCountOnly(alias,
                                                                                                                    count,
                                                                                                                    maxEventSize).result())
                         .or(success(declared))
               : success(declared);
    }

    private static Result<TruncationDeclaration> parseTruncationDeclaration(StreamSection section) {
        var policy = declaredPolicy(section);
        var idleExpiry = declaredValue(section, "truncation.group_idle_expiry", StreamValues::duration);

        return firstRefusalOr(List.of(policy, idleExpiry),
                              () -> Result.all(policy, idleExpiry).map((declared, idle) -> TruncationDeclaration.truncationDeclaration(some(declared.or(DeclarationDefaults.DEFAULT_POLICY)),
                                                                                                                                       idle)));
    }

    private static Result<HotWindowDeclaration> parseHotDeclaration(StreamSection section, long maxEventSize) {
        var maxBytes = declaredValue(section, "hot.max_bytes", StreamValues::size);
        var maxCount = declaredValue(section, "hot.max_count", StreamValues::count);

        return firstRefusalOr(List.of(maxBytes, maxCount),
                              () -> Result.all(maxBytes, maxCount).map((bytes, count) -> HotWindowDeclaration.hotWindowDeclaration(some(bytes.or(DeclarationDefaults.defaultHotMaxBytes(maxEventSize))),
                                                                                                                                   some(count.or(DeclarationDefaults.defaultHotMaxCount())))));
    }

    /// `Success(None)` when the key is absent, else the value read by `parser`, refused when malformed.
    private static Result<Option<Long>> declaredValue(StreamSection section,
                                                      String key,
                                                      Functions.Fn3<Result<Long>, String, String, String> parser) {
        return section.string(key)
                      .map(raw -> parser.apply(section.alias(),
                                               key,
                                               raw)
                                        .map(Option::some))
                      .or(success(none()));
    }

    private static Result<Option<RetentionMode>> declaredMode(StreamSection section) {
        return section.string("retention.mode")
                      .map(raw -> StreamValues.oneOf(section.alias(),
                                                     "retention.mode",
                                                     raw,
                                                     List.of("any", "all"))
                                              .map(StreamConfigParser::parseRetentionMode)
                                              .map(Option::some))
                      .or(success(none()));
    }

    private static Result<Option<TruncationPolicy>> declaredPolicy(StreamSection section) {
        return section.string("truncation.policy")
                      .map(raw -> StreamValues.oneOf(section.alias(),
                                                     "truncation.policy",
                                                     raw,
                                                     List.of("window", "until_consumed"))
                                              .map(StreamConfigParser::parseTruncationPolicy)
                                              .map(Option::some))
                      .or(success(none()));
    }

    private static TruncationPolicy parseTruncationPolicy(String value) {
        return switch (value) {
            case "until_consumed" -> TruncationPolicy.UNTIL_CONSUMED;
            default -> TruncationPolicy.WINDOW;
        };
    }

    /// The stream-storage-design 2.2 refusals on the resolved truncation declaration. They run inside the parse, so before
    /// the T-146 gate ([#refuseNotYetAvailable]): a malformed `until_consumed` block reports its own refusal, never the
    /// gate's. Under `until_consumed` the order is the stream kind, then the byte cap, then the mode; under `window`
    /// (declared or defaulted) a `group_idle_expiry` is refused.
    private static Result<StreamDeclaration> refuseTruncationShape(String alias, StreamDeclaration declared) {
        var policy = declared.truncation()
                             .flatMap(TruncationDeclaration::policy)
                             .or(DeclarationDefaults.DEFAULT_POLICY);

        return policy == TruncationPolicy.UNTIL_CONSUMED
               ? refuseUnsupportedKind(alias, declared)
               : refuseIdleExpiryUnderWindow(alias, declared);
    }

    private static Result<StreamDeclaration> refuseUnsupportedKind(String alias, StreamDeclaration declared) {
        return unsupportedKind(alias).map(kind -> new StreamDeclarationError.UntilConsumedUnsupported(alias, kind).<StreamDeclaration> result())
                              .or(() -> refuseUncapped(alias, declared));
    }

    /// The kind of a stream with no committed cursor to hold its prefix for: an `entity:` keyspace log, or a DLQ
    /// (`<stream>.dlq`). Keyed off the alias the parser is given, the only name it sees.
    private static Option<String> unsupportedKind(String alias) {
        return StreamEngineKey.reservedKindPrefixOf(alias)
                              .filter(ENTITY_KIND_PREFIX::equals)
                              .map(_ -> "entity")
                              .orElse(() -> some(alias).filter(name -> name.endsWith(DLQ_SUFFIX))
                                                .map(_ -> "DLQ"));
    }

    /// A stream with no `[retention]` block resolves the default `max_bytes`, so only a block that omits it is refused.
    private static Result<StreamDeclaration> refuseUncapped(String alias, StreamDeclaration declared) {
        return declared.retention()
                       .flatMap(RetentionDeclaration::maxBytes)
                       .isEmpty()
               ? new StreamDeclarationError.UntilConsumedUncapped(alias).result()
               : refuseModeAll(alias, declared);
    }

    private static Result<StreamDeclaration> refuseModeAll(String alias, StreamDeclaration declared) {
        return declared.retention()
                       .flatMap(RetentionDeclaration::mode)
                       .filter(RetentionMode.ALL::equals)
                       .isPresent()
               ? new StreamDeclarationError.UntilConsumedModeAll(alias).result()
               : success(declared);
    }

    private static Result<StreamDeclaration> refuseIdleExpiryUnderWindow(String alias, StreamDeclaration declared) {
        return declared.truncation()
                       .flatMap(TruncationDeclaration::groupIdleExpiryMs)
                       .isPresent()
               ? new StreamDeclarationError.GroupIdleExpiryWithoutUntilConsumed(alias).result()
               : success(declared);
    }

    /// The `[streams.<name>.consumers.<group>]` table names of one stream, one segment past the prefix.
    private static List<String> consumerSectionNames(TomlDocument doc, String streamName) {
        var consumerPrefix = STREAMS_PREFIX + streamName + ".consumers.";

        return doc.sectionNames()
                  .stream()
                  .filter(sectionName -> sectionName.startsWith(consumerPrefix))
                  .filter(sectionName -> !sectionName.substring(consumerPrefix.length())
                                                     .contains("."))
                  .toList();
    }

    /// An External stream's consumer tables are not parsed into configs, but a dashed key in one is still refused,
    /// the same as under an owned stream: no consumer key is silently ignored. A per-group `auto_offset_reset` is gated the
    /// same way ([#refuseUnavailableOffsetReset]).
    private static Result<Unit> refuseDashedConsumerSections(TomlDocument doc, String streamName) {
        var consumerPrefix = STREAMS_PREFIX + streamName + ".consumers.";

        return consumerSectionNames(doc, streamName).stream()
                                   .map(sectionName -> refuseConsumerKeys(doc,
                                                                          streamName,
                                                                          sectionName,
                                                                          sectionName.substring(consumerPrefix.length())))
                                   .reduce(success(unit()),
                                           (acc, next) -> acc.flatMap(_ -> next));
    }

    private static Result<Unit> refuseConsumerKeys(TomlDocument doc,
                                                   String streamName,
                                                   String section,
                                                   String groupName) {
        return refuseDashedConsumerKeys(doc, streamName, section, groupName).flatMap(_ -> refuseUnavailableOffsetReset(streamName,
                                                                                                                       "consumers." + groupName
                                                                                                                      + ".auto_offset_reset",
                                                                                                                       doc.getString(section,
                                                                                                                                     "auto_offset_reset")));
    }

    /// The T-147 gate: a per-group `auto_offset_reset` of `earliest` is accepted (it is what every group does today, so
    /// nothing is stored), `latest` is refused with [StreamDeclarationError.NotYetAvailable] naming S1a, which lands the
    /// behaviour, and anything else is a [StreamDeclarationError.MalformedValue]. S1a deletes this gate and its tripwire.
    private static Result<Unit> refuseUnavailableOffsetReset(String alias, String key, Option<String> raw) {
        return raw.map(value -> StreamValues.oneOf(alias,
                                                   key,
                                                   value,
                                                   List.of("earliest", "latest"))
                                            .flatMap(policy -> "latest".equals(policy)
                                                               ? new StreamDeclarationError.NotYetAvailable(alias,
                                                                                                            key,
                                                                                                            "S1a").<Unit> result()
                                                               : success(unit())))
                  .or(success(unit()));
    }

    private static Result<Map<String, ConsumerConfig>> extractConsumerConfigs(TomlDocument doc, String streamName) {
        var consumerPrefix = STREAMS_PREFIX + streamName + ".consumers.";
        var consumers = consumerSectionNames(doc, streamName).stream()
                                            .map(sectionName -> parseConsumerSection(doc,
                                                                                     streamName,
                                                                                     sectionName,
                                                                                     sectionName.substring(consumerPrefix.length())))
                                            .toList();

        return firstFailure(List.copyOf(consumers)).map(failure -> failure.<Map<String, ConsumerConfig>> map(_ -> Map.of()))
                           .or(() -> byGroup(consumers));
    }

    private static Result<Map<String, ConsumerConfig>> byGroup(List<Result<ConsumerConfig>> consumers) {
        return Result.allOf(consumers).map(configs -> configs.stream()
                                                             .collect(Collectors.toUnmodifiableMap(ConsumerConfig::groupId,
                                                                                                   Function.identity())));
    }

    /// `checkpoint_interval` is read as a duration of at least 1 ms, refused typed like every stream key (#1549);
    /// before, a value such as `5 min` threw `NumberFormatException` out of deploy validation.
    private static Result<ConsumerConfig> parseConsumerSection(TomlDocument doc,
                                                               String streamName,
                                                               String section,
                                                               String groupName) {
        return refuseConsumerKeys(doc, streamName, section, groupName).flatMap(_ -> parseCheckpointInterval(doc,
                                                                                                            streamName,
                                                                                                            section,
                                                                                                            groupName))
                                 .map(checkpointIntervalMs -> consumerConfig(doc,
                                                                             section,
                                                                             groupName,
                                                                             checkpointIntervalMs));
    }

    /// The consumer configuration a `[streams.<alias>.consumers.<group>]` section declares, read from the text of its keys
    /// (#2201 E-02): the activation binder's reading, which [InertKeyRules] judges exactly as it judges the deploy
    /// validator's. A value that does not parse is refused typed, never defaulted.
    static Result<ConsumerConfig> parseConsumerSection(StreamSection consumer) {
        var alias = consumer.alias();
        var processing = parsedConsumerKey(consumer,
                                           "processing",
                                           "one of: ordered, parallel",
                                           StreamConfigParser::parseProcessingMode,
                                           ProcessingMode.ORDERED);
        var onFailure = parsedConsumerKey(consumer,
                                          "on_failure",
                                          "one of: retry, skip, stall",
                                          StreamConfigParser::parseErrorStrategy,
                                          ErrorStrategy.RETRY);
        var checkpointMs = consumer.string("checkpoint_interval")
                                   .map(raw -> StreamValues.duration(alias, "checkpoint_interval", raw))
                                   .or(success(1000L));
        var readPreference = parsedConsumerKey(consumer,
                                               "read_preference",
                                               "one of: governor, nearest, any-replica, linearizable",
                                               StreamConfigParser::parseReadPreference,
                                               ReadPreference.GOVERNOR);
        var config = Result.all(consumer.integer("batch_size").map(value -> value.or(1)),
                                processing,
                                onFailure,
                                checkpointMs,
                                consumer.integer("max_retries").map(value -> value.or(3)),
                                readPreference)
                           .map((batch, mode, strategy, interval, retries, preference) -> ConsumerConfig.consumerConfig(alias,
                                                                                                                        batch,
                                                                                                                        mode,
                                                                                                                        strategy,
                                                                                                                        interval,
                                                                                                                        retries,
                                                                                                                        consumer.string("dead_letter")
                                                                                                                                .or(""),
                                                                                                                        preference));

        return refuseUnavailableOffsetReset(alias, "auto_offset_reset", consumer.string("auto_offset_reset")).flatMap(_ -> config);
    }

    private static <T> Result<T> parsedConsumerKey(StreamSection consumer,
                                                   String key,
                                                   String expected,
                                                   Functions.Fn1<Option<T>, String> parser,
                                                   T defaultValue) {
        return consumer.string(key)
                       .map(raw -> parser.apply(raw)
                                         .toResult(new StreamDeclarationError.MalformedValue(consumer.alias(),
                                                                                             key,
                                                                                             raw,
                                                                                             expected)))
                       .or(success(defaultValue));
    }

    private static Result<Long> parseCheckpointInterval(TomlDocument doc,
                                                        String streamName,
                                                        String section,
                                                        String groupName) {
        return doc.getString(section, "checkpoint_interval")
                  .map(raw -> StreamValues.duration(streamName, "consumers." + groupName + ".checkpoint_interval", raw))
                  .or(success(1000L));
    }

    /// A consumer key spelled with dashes (`batch-size`) is refused, naming its snake_case spelling: the parser reads
    /// only the snake_case keys, so the dashed one would otherwise be ignored and its default applied silently.
    private static Result<Unit> refuseDashedConsumerKeys(TomlDocument doc,
                                                         String streamName,
                                                         String section,
                                                         String groupName) {
        var dashed = doc.keys(section)
                        .stream()
                        .filter(key -> key.indexOf('-') >= 0 && CONSUMER_SECTION_KEYS.contains(key.replace('-', '_')))
                        .sorted()
                        .toList();

        return dashed.isEmpty()
               ? success(unit())
               : new StreamDeclarationError.UnknownStreamKeys(streamName + ".consumers." + groupName,
                                                              dashed,
                                                              dashedSuggestions(dashed)).result();
    }

    private static Map<String, String> dashedSuggestions(List<String> dashed) {
        return dashed.stream()
                     .collect(Collectors.toUnmodifiableMap(Function.identity(),
                                                           key -> key.replace('-', '_')));
    }

    private static ConsumerConfig consumerConfig(TomlDocument doc,
                                                 String section,
                                                 String groupName,
                                                 long checkpointIntervalMs) {
        var batchSize = doc.getInt(section, "batch_size").or(1);
        var processing = doc.getParsed(section,
                                       "processing",
                                       "one of: ordered, parallel",
                                       StreamConfigParser::parseProcessingMode)
                            .or(ProcessingMode.ORDERED);
        var onFailure = doc.getParsed(section,
                                      "on_failure",
                                      "one of: retry, skip, stall",
                                      StreamConfigParser::parseErrorStrategy)
                           .or(ErrorStrategy.RETRY);
        var maxRetries = doc.getInt(section, "max_retries").or(3);
        var deadLetterStream = doc.getString(section, "dead_letter").or("");
        var readPreference = doc.getParsed(section,
                                           "read_preference",
                                           "one of: governor, nearest, any-replica, linearizable",
                                           StreamConfigParser::parseReadPreference)
                                .or(ReadPreference.GOVERNOR);

        return ConsumerConfig.consumerConfig(groupName,
                                             batchSize,
                                             processing,
                                             onFailure,
                                             checkpointIntervalMs,
                                             maxRetries,
                                             deadLetterStream,
                                             readPreference);
    }

    private static Option<ProcessingMode> parseProcessingMode(String value) {
        return switch (value.toLowerCase(Locale.ROOT)) {
            case "ordered" -> some(ProcessingMode.ORDERED);
            case "parallel" -> some(ProcessingMode.PARALLEL);
            default -> none();
        };
    }

    private static ConsistencyMode parseConsistencyMode(String value) {
        return switch (value.toLowerCase(Locale.ROOT)) {
            case "strong" -> ConsistencyMode.STRONG;
            default -> ConsistencyMode.EVENTUAL;
        };
    }

    private static RetentionMode parseRetentionMode(String value) {
        return switch (value.toLowerCase(Locale.ROOT)) {
            case "all" -> RetentionMode.ALL;
            default -> RetentionMode.ANY;
        };
    }

    private static StreamCompression parseCompression(String value) {
        return switch (value.toLowerCase(Locale.ROOT)) {
            case "lz4" -> StreamCompression.LZ4;
            case "zstd" -> StreamCompression.ZSTD;
            default -> StreamCompression.NONE;
        };
    }

    private static Option<ReadPreference> parseReadPreference(String value) {
        return switch (value.toLowerCase(Locale.ROOT)) {
            case "governor" -> some(ReadPreference.GOVERNOR);
            case "nearest" -> some(ReadPreference.NEAREST);
            case "any-replica", "any_replica", "any", "replica", "follower-only", "follower_only", "follower" -> some(ReadPreference.ANY_REPLICA);
            case "linearizable", "linearizable-read", "strong-read" -> some(ReadPreference.LINEARIZABLE);
            default -> none();
        };
    }

    private static Option<ErrorStrategy> parseErrorStrategy(String value) {
        return switch (value.toLowerCase(Locale.ROOT)) {
            case "retry" -> some(ErrorStrategy.RETRY);
            case "skip" -> some(ErrorStrategy.SKIP);
            case "stall" -> some(ErrorStrategy.STALL);
            default -> none();
        };
    }
}
