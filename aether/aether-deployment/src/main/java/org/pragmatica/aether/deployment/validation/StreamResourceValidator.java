// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.validation;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.stream.Stream;

import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.slice.ConsumerConfig;
import org.pragmatica.aether.slice.ReplicationContext;
import org.pragmatica.aether.slice.ReplicationFactors;
import org.pragmatica.aether.slice.ReplicationFactorsError;
import org.pragmatica.aether.slice.ReplicationWarning;
import org.pragmatica.aether.slice.StreamConfig;
import org.pragmatica.aether.slice.StreamDeclaration;
import org.pragmatica.aether.slice.TruncationDeclaration;
import org.pragmatica.aether.slice.TruncationPolicy;
import org.pragmatica.aether.slice.blueprint.BlueprintNamespace;
import org.pragmatica.aether.slice.blueprint.InertKeyRules;
import org.pragmatica.aether.slice.blueprint.StreamConfigParser;
import org.pragmatica.aether.slice.blueprint.StreamConfigParser.PartitionedStreamResources;
import org.pragmatica.aether.slice.blueprint.StreamConfigParser.RefusedSection;
import org.pragmatica.aether.slice.blueprint.StreamDeclarationError;
import org.pragmatica.aether.slice.blueprint.StreamSection;
import org.pragmatica.aether.slice.blueprint.StreamSourceError;
import org.pragmatica.aether.slice.resource.ResourceName;
import org.pragmatica.aether.slice.resource.ResourceAddress;
import org.pragmatica.aether.slice.resource.ResourceAddress.ResourceAddressError;
import org.pragmatica.aether.slice.resource.ResourceVersion.ResourceVersionError;
import org.pragmatica.aether.slice.stream.DeclarationDefaults;
import org.pragmatica.aether.slice.stream.StreamResource;
import org.pragmatica.aether.slice.stream.StreamVersionSpec;
import org.pragmatica.aether.slice.stream.StreamVersionSpec.StreamVersionSpecError;
import org.pragmatica.config.toml.TomlDocument;
import org.pragmatica.config.toml.TomlParser;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.utils.Causes.CompositeCause;

import static org.pragmatica.aether.slice.resource.ResourceAddress.ResourceAddressError.General.*;


/// Deploy-time validator that enforces spec §15.1 runtime gates over a blueprint's stream
/// resources, aggregating **all** failures via [Result#allOf] (spec §15.1.1) instead of
/// short-circuiting at the first error.
///
/// Reusable from both the artifact-deploy path ([org.pragmatica.aether.deployment.cluster.BlueprintService#publishFromArtifact])
/// and the validate route. Returns:
///  - [Result#success] with [ValidatedStreamResources] (parsed map + non-blocking warnings) on
///    pass.
///  - [Result#failure] carrying [StreamValidationFailures] (a [CompositeCause] of
///    [StreamValidationFailure] entries + the warnings collected up to the failure point) on
///    rejection.
///
/// The HTTP route handler is responsible for translating that failure into a 422 response —
/// the validator itself does not depend on `http-routing` so it stays reusable from the CLI / audit
/// paths too (spec §15.1.2).
@SuppressWarnings("JBCT-SEQ-01")
public sealed interface StreamResourceValidator {
    String RULE_NAMESPACE_RESERVED = "namespace-reserved";
    /// #1282: a blueprint `External` source naming a stream kind only the runtime provisions.
    String RULE_SOURCE_RESERVED_KIND = "source-reserved-kind";
    /// #1338: a `system` External source declared with a role that writes; system streams are read-only to blueprints.
    String RULE_SOURCE_SYSTEM_NOT_CONSUMER = "source-system-not-consumer";
    String RULE_RESOURCES_PARSE = "resources-toml-parse";
    /// Per-section rule ids, one per parser cause TYPE ([#ruleFor]).
    String RULE_VERSION_AND_SOURCE_EXCLUSIVE = "version-and-source-mutually-exclusive";
    String RULE_PRODUCER_VERSION_EXACT = "producer-version-must-be-exact";
    String RULE_PARTITIONS_OVER_CEILING = "partitions-over-ceiling";
    /// #1564: a `replication_factor`/`confirmation_factor` the declaration resolution refuses.
    String RULE_REPLICATION_POLICY_INVALID = "replication-policy-invalid";
    /// #1564: a `replication_factor` above the cluster's desired core count (R7).
    String RULE_REPLICATION_EXCEEDS_CORE_COUNT = "replication-exceeds-core-count";
    String RULE_UNKNOWN_STREAM_KEY = "unknown-stream-key";
    String RULE_STREAM_KEY_INVALID = "stream-key-invalid";
    /// #3333: a `[retention]` block that declares no bound, and one that declares `max_count` without `max_bytes`.
    String RULE_RETENTION_UNDECLARED = "retention-undeclared";
    String RULE_RETENTION_COUNT_ONLY = "retention-count-only";
    /// #3333 (stream-storage-design 2.2): the hot window and replay-window share floors against the seal and ring constants.
    String RULE_HOT_WINDOW_BELOW_SEAL_RUNS = "hot-window-below-seal-runs";
    String RULE_HOT_WINDOW_BELOW_MAX_EVENT = "hot-window-below-max-event";
    String RULE_RETENTION_SHARE_TOO_SMALL = "retention-share-too-small";
    String RULE_RETENTION_COUNT_UNINDEXABLE = "retention-count-unindexable";
    /// #3333: a key whose release has not merged yet (T-146).
    String RULE_NOT_YET_AVAILABLE = "not-yet-available";
    /// #3333 (stream-storage-design 2.2, T-163): the `until_consumed` shape refusals, a `group_idle_expiry` under `window`,
    /// and a section declaring both retention models.
    String RULE_UNTIL_CONSUMED_UNCAPPED = "until-consumed-uncapped";
    String RULE_UNTIL_CONSUMED_MODE_ALL = "until-consumed-mode-all";
    String RULE_UNTIL_CONSUMED_UNSUPPORTED = "until-consumed-unsupported";
    String RULE_GROUP_IDLE_EXPIRY_WITHOUT_UNTIL_CONSUMED = "group-idle-expiry-without-until-consumed";
    String RULE_CONFLICTING_DECLARATION_MODELS = "conflicting-declaration-models";
    String RULE_SOURCE_ADDRESS_INVALID = "source-address-invalid";
    String RULE_NAMESPACE_INVALID = "namespace-invalid";
    String RULE_STREAM_NAME_INVALID = "stream-name-invalid";
    String RULE_VERSION_FORMAT_INVALID = "version-format-invalid";
    String RULE_STREAM_RESOURCE_INVALID = "stream-resource-invalid";
    String RULE_BLUEPRINT_NAMESPACE = "blueprint-namespace-invalid";
    String RULE_VERSION_PIN_RECOMMENDED = "version-pin-recommended";
    String RULE_INERT_STREAM_CONFIG = "inert-stream-config-key";
    String RULE_INERT_CONSUMER_CONFIG = "inert-consumer-config-key";
    /// #3334 (section 2.5): a redeploy that changes an immutable key of a stream that is already committed, by these four
    /// ids. The refusal here is per row visibility: the change is refused at deploy validation when the committed row is
    /// visible in the validating node's KV; otherwise (the row is not yet written, or the local KV lags its commit) it
    /// passes. Nothing serialises validation against the row's write.
    ///
    /// The guarantee for all four (the factors, #1728, among them) is the KV applier's, which refuses a config that changes
    /// one over a committed stream, whoever writes it. A refused write is never published, so no
    /// `StreamConfigChangeNotApplied` is raised for it: a declared create fails naming the setting, and the management and
    /// publish paths log a WARN on the writing node only, when their own proposal is the refused one. A slice's publisher or
    /// consumer binding is not failed over the partition count alone: it routes by the committed count and WARNs (#3263).
    String RULE_PARTITION_COUNT_IMMUTABLE = "partition-count-immutable";
    String RULE_FACTORS_IMMUTABLE = "replication-factors-immutable";
    String RULE_TRUNCATION_POLICY_IMMUTABLE = "truncation-policy-immutable";
    String RULE_STORAGE_KEY_IMMUTABLE = "storage-key-immutable";
    /// #1262: a STRONG declaration fails the deploy through [#ensureHonourableConsistency], which runs
    /// before the bindings are derived. Its own id, so a runbook, a UI or a test keying on the rule can
    /// tell the refusal from the per-section class (#1336: see [#partition] for which other rules gate).
    String RULE_UNSUPPORTED_CONSISTENCY = "unsupported-stream-consistency";
    String STREAMS_SECTION_PREFIX = "streams.";
    String STRONG = "strong";
    List<String> CONSISTENCY_KEYS = List.of("consistency_mode", "consistency");

    /// #1336: per-section rules whose violation refuses the deploy instead of dropping the one alias —
    /// see [#partition]. Data, so a ruling flips one line. [#RULE_UNSUPPORTED_CONSISTENCY] is not listed
    /// because [#ensureHonourableConsistency] refuses it before any partition runs.
    Set<String> GATING_SECTION_RULES = Set.of(RULE_SOURCE_RESERVED_KIND,
                                              RULE_SOURCE_SYSTEM_NOT_CONSUMER,
                                              RULE_INERT_STREAM_CONFIG,
                                              RULE_INERT_CONSUMER_CONFIG,
                                              RULE_PARTITION_COUNT_IMMUTABLE,
                                              RULE_FACTORS_IMMUTABLE,
                                              RULE_TRUNCATION_POLICY_IMMUTABLE,
                                              RULE_STORAGE_KEY_IMMUTABLE);

    /// Run the full validation pass for a deploy attempt.
    ///
    /// `resourcesConfig` is the raw `resources.toml` content from the blueprint artifact (absent
    /// when the blueprint declares no resources). `blueprintArtifact` carries the Maven coords
    /// from which the namespace is derived. `roleHints` maps a stream alias to its inferred role
    /// per spec §11.1.2 — empty when no slice manifests are available (e.g., legacy DSL path).
    static Result<ValidatedStreamResources> validate(Option<String> resourcesConfig,
                                                     Artifact blueprintArtifact,
                                                     Map<String, String> roleHints,
                                                     ReplicationContext replication) {
        var failures = new ArrayList<StreamValidationFailure>();
        var warnings = new ArrayList<StreamValidationWarning>();

        guardBlueprintNamespace(blueprintArtifact, failures);
        var resources = parseResourcesOrCollect(resourcesConfig, roleHints, replication, failures);

        if (failures.isEmpty()) {
            guardInertConfig(resources, resourcesConfig, failures);
            resourcesConfig.onPresent(toml -> failures.addAll(consistencyFailures(toml)));
        }

        if (failures.isEmpty()) {
            collectMultiVersionWarnings(resources, resourcesConfig, roleHints, warnings);
            collectReplicationWarnings(resources, resourcesConfig, replication, warnings);
            collectDeclarationWarnings(resources, resourcesConfig, replication, warnings);
        }

        if (failures.isEmpty()) {
            return Result.success(ValidatedStreamResources.validatedStreamResources(resources, warnings));
        }

        return StreamValidationFailures.streamValidationFailures(List.copyOf(failures),
                                                                 List.copyOf(warnings))
                                       .result();
    }

    /// #1336 — the deploy path's pass. [#validate] answers all-or-nothing, which is right for a refusal
    /// and wrong for a fold: `BlueprintService` took its failure as "no bindings", so one invalid
    /// `[streams.X]` section cost every valid declaration beside it. This pass keeps the two apart.
    ///
    ///  - A section that fails a rule is REJECTED: its alias gets no binding, the failure names it by
    ///    field and rule in [StreamValidationPartition#rejected], and every other section still binds.
    ///    A slice using a rejected alias fails at load naming that alias (`UnboundStreamAlias`); the
    ///    other slices are unaffected.
    ///  - A [Result#failure] is GATING: the deploy is refused with every failure found. Gating rules,
    ///    and why each leaves nothing to bind: [#RULE_RESOURCES_PARSE] — the document does not parse,
    ///    so no section has an outcome to keep; [#RULE_BLUEPRINT_NAMESPACE]/[#RULE_NAMESPACE_RESERVED]
    ///    raised on the blueprint artifact while at least one stream is declared — the namespace
    ///    prefixes every owned address, so there is no per-alias subset that survives it. With no
    ///    stream declared the namespace failure is reported and gates nothing.
    ///    [#RULE_SOURCE_RESERVED_KIND] (#1282), ruled gating for #1336: the management API refuses a
    ///    reserved stream kind with a typed 4xx on every mint path, and a deploy must refuse the same
    ///    declaration the same way — a deliberate reach into a reserved namespace, not a config slip —
    ///    rather than drop the alias and let the slice fail at load. Listed in [#GATING_SECTION_RULES].
    ///    [#RULE_INERT_STREAM_CONFIG] and [#RULE_INERT_CONSUMER_CONFIG] (#3269, owner ruling 2026-11-14,
    ///    amending #1336): a key the runtime would silently ignore refuses the deploy rather than drop the
    ///    alias, for the same reason. A key leaves [#GATING_SECTION_RULES] when it is wired.
    ///    [#RULE_PARTITION_COUNT_IMMUTABLE], [#RULE_FACTORS_IMMUTABLE], [#RULE_TRUNCATION_POLICY_IMMUTABLE] and
    ///    [#RULE_STORAGE_KEY_IMMUTABLE] (#3334, section 2.5): a redeploy that changes an immutable key of a stream whose
    ///    config is already committed (the overload taking the committed rows) refuses the publish when the committed row
    ///    is visible in the validating node's KV, so nothing applies and the committed row stays as it is; otherwise the
    ///    publish passes and the KV applier refuses the write of the changed config. The inert gate wins while a key is inert (R-12): an alias
    ///    already refused as inert is not compared.
    ///
    /// Every other rule is per-section — the parser's, one id per cause type ([#ruleFor]):
    /// [#RULE_VERSION_AND_SOURCE_EXCLUSIVE], [#RULE_PRODUCER_VERSION_EXACT], [#RULE_PARTITIONS_OVER_CEILING],
    /// [#RULE_REPLICATION_POLICY_INVALID], [#RULE_REPLICATION_EXCEEDS_CORE_COUNT], [#RULE_UNKNOWN_STREAM_KEY], [#RULE_STREAM_KEY_INVALID], [#RULE_RETENTION_UNDECLARED], [#RULE_RETENTION_COUNT_ONLY], [#RULE_HOT_WINDOW_BELOW_SEAL_RUNS], [#RULE_HOT_WINDOW_BELOW_MAX_EVENT], [#RULE_RETENTION_SHARE_TOO_SMALL], [#RULE_RETENTION_COUNT_UNINDEXABLE], [#RULE_NOT_YET_AVAILABLE], [#RULE_SOURCE_ADDRESS_INVALID], [#RULE_NAMESPACE_INVALID],
    /// [#RULE_STREAM_NAME_INVALID], [#RULE_VERSION_FORMAT_INVALID], [#RULE_STREAM_RESOURCE_INVALID] for a cause
    /// type not named here. Each names the alias it sits under, taken from the section the parser
    /// refused, never from message text. [#RULE_NAMESPACE_RESERVED] on an External source has no producer at
    /// this head: `ResourceAddress.resourceAddress(String)` accepts `system:` (spec §11.2 allows it).
    ///
    /// #1564: every owned section's `replication_factor`/`confirmation_factor` resolve against `replication` — the
    /// committed cluster defaults and desired core count — and the warnings the declarations raise ride out in
    /// [StreamValidationPartition#warnings].
    static Result<StreamValidationPartition> partition(Option<String> resourcesConfig,
                                                       Artifact blueprintArtifact,
                                                       Map<String, String> roleHints,
                                                       ReplicationContext replication) {
        return partition(resourcesConfig, blueprintArtifact, roleHints, replication, engineKey -> Option.none());
    }

    /// #3334 (section 2.5): [#partition] with the committed stream rows, keyed by engine key (the address
    /// `namespace:alias:version`, which is the `StreamConfigKey` name the create path commits under). An owned alias
    /// with an exact version whose row exists is compared with it ([#committedRowFailures]); an alias with no row (a first
    /// deploy) or a `latest` version (no concrete address at deploy time) is not. So an immutable-key change is refused at
    /// deploy validation when the committed row is visible in the validating node's KV; otherwise (no row visible yet, a
    /// `latest` alias, or a local KV that lags) it passes, and the declared create or the KV applier refuses the change.
    static Result<StreamValidationPartition> partition(Option<String> resourcesConfig,
                                                       Artifact blueprintArtifact,
                                                       Map<String, String> roleHints,
                                                       ReplicationContext replication,
                                                       Function<String, Option<StreamConfig>> committedRows) {
        BiFunction<String, StreamResource.Owned, Option<StreamConfig>> committedFor = (alias, owned) -> committedRow(blueprintArtifact,
                                                                                                                     committedRows,
                                                                                                                     alias,
                                                                                                                     owned);
        var namespaceFailures = new ArrayList<StreamValidationFailure>();

        guardBlueprintNamespace(blueprintArtifact, namespaceFailures);

        return resourcesConfig.map(toml -> StreamConfigParser.parseResourcesPartitioned(toml,
                                                                                        roleHints,
                                                                                        replication.defaults()))
                              .or(Result.success(PartitionedStreamResources.partitionedStreamResources(Map.of(),
                                                                                                       List.of())))
                              .mapError(cause -> gating(namespaceFailures,
                                                        List.of(documentFailure(cause))))
                              .flatMap(parsed -> partition(parsed,
                                                           resourcesConfig,
                                                           roleHints,
                                                           replication,
                                                           committedFor,
                                                           namespaceFailures));
    }

    private static Result<StreamValidationPartition> partition(PartitionedStreamResources parsed,
                                                               Option<String> resourcesConfig,
                                                               Map<String, String> roleHints,
                                                               ReplicationContext replication,
                                                               BiFunction<String, StreamResource.Owned, Option<StreamConfig>> committedFor,
                                                               List<StreamValidationFailure> namespaceFailures) {
        var accepted = new LinkedHashMap<String, StreamResource>();
        var rejected = new ArrayList<StreamValidationFailure>();
        var warnings = new ArrayList<StreamValidationWarning>();

        parsed.rejected().forEach(cause -> rejected.add(toFailure(cause)));
        parsed.accepted()
              .forEach((alias, resource) -> acceptOrReject(alias,
                                                           resource,
                                                           resourcesConfig,
                                                           replication,
                                                           committedFor,
                                                           accepted,
                                                           rejected));
        var declaresStreams = !parsed.accepted().isEmpty() || !parsed.rejected().isEmpty();
        var gatesBySection = rejected.stream().anyMatch(failure -> GATING_SECTION_RULES.contains(failure.rule()));

        if ((!namespaceFailures.isEmpty() && declaresStreams) || gatesBySection) {
            return gating(namespaceFailures, rejected).result();
        }

        rejected.addAll(namespaceFailures);
        collectMultiVersionWarnings(accepted, resourcesConfig, roleHints, warnings);
        collectReplicationWarnings(accepted, resourcesConfig, replication, warnings);
        collectDeclarationWarnings(accepted, resourcesConfig, replication, warnings);

        return Result.success(StreamValidationPartition.streamValidationPartition(accepted, rejected, warnings));
    }

    private static void acceptOrReject(String alias,
                                       StreamResource resource,
                                       Option<String> resourcesConfig,
                                       ReplicationContext replication,
                                       BiFunction<String, StreamResource.Owned, Option<StreamConfig>> committedFor,
                                       Map<String, StreamResource> accepted,
                                       List<StreamValidationFailure> rejected) {
        var inert = new ArrayList<StreamValidationFailure>();

        if (resource instanceof StreamResource.Owned owned) {
            guardOwnedName(alias, inert);
            guardCoreCount(alias, owned.config(), replication, inert);
            guardStreamConfig(alias, owned.config(), inert);
            resourcesConfig.onPresent(toml -> guardDeclarationTables(alias, toml, inert));
            resourcesConfig.onPresent(toml -> guardConsumerConfigs(alias, toml, inert));
            guardCommittedRow(alias, owned, committedFor, inert);
        }

        if (inert.isEmpty()) {
            accepted.put(alias, resource);
        } else {
            rejected.addAll(inert);
        }
    }

    /// #3334 (section 2.5), R-12: the inert gate wins while a key is inert, so the committed row is compared only for an
    /// alias that has no inert failure yet (`failures` holds this alias's failures at the call).
    private static void guardCommittedRow(String alias,
                                          StreamResource.Owned owned,
                                          BiFunction<String, StreamResource.Owned, Option<StreamConfig>> committedFor,
                                          List<StreamValidationFailure> failures) {
        if (failures.isEmpty()) {
            committedFor.apply(alias, owned)
                        .onPresent(committed -> failures.addAll(committedRowFailures(alias,
                                                                                     owned.config(),
                                                                                     committed)));
        }
    }

    /// The committed row of an owned alias: its engine key is the address the bindings carry
    /// (`BlueprintService#toNamedAddresses` derives it the same way), so it exists only for an exact version.
    private static Option<StreamConfig> committedRow(Artifact blueprintArtifact,
                                                     Function<String, Option<StreamConfig>> committedRows,
                                                     String alias,
                                                     StreamResource.Owned owned) {
        return switch (owned.version()) {
            case StreamVersionSpec.Exact exact -> BlueprintNamespace.deriveNamespace(blueprintArtifact).flatMap(namespace -> ResourceAddress.resourceAddress(namespace,
                                                                                                                                                             alias,
                                                                                                                                                             exact.version())).option().flatMap(address -> committedRows.apply(address.asString()));
            case StreamVersionSpec.Latest _ -> Option.none();
        };
    }

    /// #3334 (section 2.5): the immutable keys of a committed stream, compared on model objects (`declared` is the
    /// resolved declaration, `committed` the row). The partition count and the truncation policy may not change; the
    /// replication and confirmation factors may not change, up or down; `max_event_size` and `encryption_key_id` may not change.
    /// Compression is online and has no rule. Mirrors what the node enforces (`StreamPartitionManager#notAppliedReason`),
    /// which stays the backstop for a local KV that lags a commit.
    static List<StreamValidationFailure> committedRowFailures(String alias,
                                                              StreamConfig declared,
                                                              StreamConfig committed) {
        var field = "[streams." + alias + "]";

        return Stream.of(partitionCountFailure(field, declared, committed),
                         factorsFailure(field, declared, committed),
                         truncationFailure(field, declared, committed),
                         maxEventSizeFailure(field, declared, committed),
                         encryptionKeyFailure(field, declared, committed))
                     .flatMap(Option::stream)
                     .toList();
    }

    private static Option<StreamValidationFailure> partitionCountFailure(String field,
                                                                         StreamConfig declared,
                                                                         StreamConfig committed) {
        return declared.partitions() == committed.partitions()
               ? Option.none()
               : Option.some(StreamValidationFailure.streamValidationFailure(field,
                                                                             RULE_PARTITION_COUNT_IMMUTABLE,
                                                                             "partitions " + declared.partitions()
                                                                            + " differs from the committed " + committed.partitions()
                                                                            + ": the partition count of an existing stream cannot change"));
    }

    /// Refused when the declared factors are not the committed ones, in either direction.
    private static Option<StreamValidationFailure> factorsFailure(String field,
                                                                  StreamConfig declared,
                                                                  StreamConfig committed) {
        return declared.replication()
                       .equals(committed.replication())
               ? Option.none()
               : Option.some(StreamValidationFailure.streamValidationFailure(field,
                                                                             RULE_FACTORS_IMMUTABLE,
                                                                             "stream '" + committed.name()
                                                                            + "' is committed with " + committed.replication()
                                                                            + " and the declaration now resolves to " + declared.replication()
                                                                            + "; the factors of an existing stream cannot change: destroy the stream and create it again"));
    }

    private static Option<StreamValidationFailure> truncationFailure(String field,
                                                                     StreamConfig declared,
                                                                     StreamConfig committed) {
        var declaredPolicy = truncationPolicy(declared);
        var committedPolicy = truncationPolicy(committed);

        return declaredPolicy.equals(committedPolicy)
               ? Option.none()
               : Option.some(StreamValidationFailure.streamValidationFailure(field,
                                                                             RULE_TRUNCATION_POLICY_IMMUTABLE,
                                                                             "truncation policy " + declaredPolicy.map(Enum::name)
                                                                                                                  .or("unset")
                                                                            + " differs from the committed " + committedPolicy.map(Enum::name)
                                                                                                                              .or("unset")
                                                                            + ": the truncation policy of an existing stream cannot change"));
    }

    /// A row with no stored declaration, or a declaration with no policy, is a [DeclarationDefaults#DEFAULT_POLICY] (`window`)
    /// stream: the one constant the parser resolves for a section that names none, so a stream committed before the declaration existed can be redeployed.
    private static Option<TruncationPolicy> truncationPolicy(StreamConfig config) {
        return Option.some(config.declaration()
                                 .flatMap(StreamDeclaration::truncation)
                                 .flatMap(TruncationDeclaration::policy)
                                 .or(DeclarationDefaults.DEFAULT_POLICY));
    }

    private static Option<StreamValidationFailure> maxEventSizeFailure(String field,
                                                                       StreamConfig declared,
                                                                       StreamConfig committed) {
        return declared.maxEventSizeBytes() == committed.maxEventSizeBytes()
               ? Option.none()
               : Option.some(storageKeyFailure(field,
                                               "max_event_size",
                                               String.valueOf(declared.maxEventSizeBytes()),
                                               String.valueOf(committed.maxEventSizeBytes())));
    }

    private static Option<StreamValidationFailure> encryptionKeyFailure(String field,
                                                                        StreamConfig declared,
                                                                        StreamConfig committed) {
        return declared.encryptionKeyId()
                       .equals(committed.encryptionKeyId())
               ? Option.none()
               : Option.some(storageKeyFailure(field,
                                               "encryption_key_id",
                                               declared.encryptionKeyId().or("unset"),
                                               committed.encryptionKeyId().or("unset")));
    }

    private static StreamValidationFailure storageKeyFailure(String field,
                                                             String key,
                                                             String declared,
                                                             String committed) {
        return StreamValidationFailure.streamValidationFailure(field,
                                                               RULE_STORAGE_KEY_IMMUTABLE,
                                                               key
                                                              + " '" + declared
                                                              + "' differs from the committed '" + committed
                                                              + "': a storage key of an existing stream cannot change");
    }

    private static StreamValidationFailures gating(List<StreamValidationFailure> first,
                                                   List<StreamValidationFailure> rest) {
        var failures = new ArrayList<>(first);

        failures.addAll(rest);

        return StreamValidationFailures.streamValidationFailures(failures, List.of());
    }

    /// #1262 deploy gate, run BEFORE [#partition] derives any binding: a stream declaring `STRONG`
    /// consistency fails the deploy. No write path can honour it (the consensus
    /// publish path has no production caller), so deploying it would produce a stream every write refuses.
    /// `BlueprintService` runs this on every `resources.toml` it deploys, on both the artifact and the body
    /// publish path, before any command is applied — and regardless of `registerOnly`, so a STRONG blueprint
    /// cannot even be registered. Reported under [#RULE_UNSUPPORTED_CONSISTENCY], not [#RULE_INERT_STREAM_CONFIG]
    /// (which also refuses the deploy, but from [#partition], after this gate).
    static Result<Unit> ensureHonourableConsistency(Option<String> resourcesConfig) {
        var failures = resourcesConfig.map(StreamResourceValidator::consistencyFailures).or(List.of());

        return failures.isEmpty()
               ? Result.unitResult()
               : StreamValidationFailures.streamValidationFailures(failures,
                                                                   List.of())
                                         .result();
    }

    /// A STRONG declaration under either key. `consistency` is the key `StreamConfigParser` reads, and since
    /// #1549 the parse slice activation runs too, so it is the one that reaches the write path.
    /// `consistency_mode` is the record-binder spelling that reached the runtime before #1549; the parser
    /// now refuses it as an unknown key, and a STRONG under it is still refused here as a gating failure so
    /// the deploy names the guarantee it cannot honour rather than only the misspelling.
    /// Read from the raw TOML so the check sees exactly the text the binder sees.
    private static List<StreamValidationFailure> consistencyFailures(String toml) {
        return TomlParser.parse(toml)
                         .map(StreamResourceValidator::consistencyFailures)
                         .or(List.of());
    }

    private static List<StreamValidationFailure> consistencyFailures(TomlDocument doc) {
        return doc.sectionNames()
                  .stream()
                  .filter(StreamResourceValidator::isStreamDeclarationSection)
                  .flatMap(section -> strongDeclarations(doc, section))
                  .toList();
    }

    private static Stream<StreamValidationFailure> strongDeclarations(TomlDocument doc, String section) {
        return CONSISTENCY_KEYS.stream().flatMap(key -> strongDeclaration(doc, section, key).stream());
    }

    private static Option<StreamValidationFailure> strongDeclaration(TomlDocument doc, String section, String key) {
        return doc.getString(section, key)
                  .filter(STRONG::equalsIgnoreCase)
                  .map(_ -> unsupportedConsistency(section, key));
    }

    private static boolean isStreamDeclarationSection(String section) {
        return section.startsWith(STREAMS_SECTION_PREFIX) && !section.substring(STREAMS_SECTION_PREFIX.length())
                                                                     .contains(".");
    }

    private static StreamValidationFailure unsupportedConsistency(String section, String key) {
        return StreamValidationFailure.streamValidationFailure("[" + section + "]",
                                                               RULE_UNSUPPORTED_CONSISTENCY,
                                                               InertKeyRules.strongConsistencyMessage(key));
    }

    private static void guardBlueprintNamespace(Artifact blueprintArtifact, List<StreamValidationFailure> failures) {
        BlueprintNamespace.deriveNamespace(blueprintArtifact).onFailure(cause -> failures.add(StreamValidationFailure.streamValidationFailure(blueprintArtifact.asString(),
                                                                                                                                              classifyNamespaceFailure(cause),
                                                                                                                                              cause)));
    }

    private static String classifyNamespaceFailure(Cause cause) {
        return cause.message()
                    .toLowerCase(Locale.ROOT)
                    .contains("reserved")
               ? RULE_NAMESPACE_RESERVED
               : RULE_BLUEPRINT_NAMESPACE;
    }

    private static Map<String, StreamResource> parseResourcesOrCollect(Option<String> resourcesConfig,
                                                                       Map<String, String> roleHints,
                                                                       ReplicationContext replication,
                                                                       List<StreamValidationFailure> failures) {
        return resourcesConfig.map(toml -> StreamConfigParser.parseResourcesAggregating(toml,
                                                                                        roleHints,
                                                                                        replication.defaults()))
                              .or(Result.success(Map.<String, StreamResource> of()))
                              .fold(cause -> collectParseFailures(cause, failures),
                                    map -> map);
    }

    private static Map<String, StreamResource> collectParseFailures(Cause cause,
                                                                    List<StreamValidationFailure> failures) {
        if (cause instanceof CompositeCause composite) {
            composite.stream().forEach(inner -> failures.add(toFailure(inner)));
        } else {
            failures.add(toFailure(cause));
        }

        return Map.of();
    }

    /// #1336 review B1/B2: the field is the alias the parser refused, the rule is the cause's TYPE. Nothing
    /// is read from message text — the text quotes keys and lines (`Duplicate key … 'version'`), and a
    /// keyword guess mislabelled a document-level parse failure as `version-format-invalid` at
    /// `[streams.version]`, and an unparseable `source` as `namespace-invalid` at `[streams]`.
    private static StreamValidationFailure toFailure(Cause cause) {
        return switch (cause) {
            case RefusedSection refused -> StreamValidationFailure.streamValidationFailure("[streams." + refused.alias() + "]",
                                                                                           ruleFor(refused.cause()),
                                                                                           refused);
            default -> documentFailure(cause);
        };
    }

    /// A cause with no section: the document itself did not parse.
    private static StreamValidationFailure documentFailure(Cause cause) {
        return StreamValidationFailure.streamValidationFailure("[streams]", RULE_RESOURCES_PARSE, cause);
    }

    /// Every per-section cause the parser can raise at this head, by type. An unknown type is
    /// [#RULE_STREAM_RESOURCE_INVALID] — a new parser refusal is reported honestly as "this section is
    /// invalid" until a rule is named for it here.
    private static String ruleFor(Cause cause) {
        return switch (cause) {
            case StreamSourceError.ReservedKindSource _ -> RULE_SOURCE_RESERVED_KIND;
            case StreamSourceError.SystemSourceNotConsumer _ -> RULE_SOURCE_SYSTEM_NOT_CONSUMER;
            case StreamDeclarationError.VersionAndSourceBothSet _ -> RULE_VERSION_AND_SOURCE_EXCLUSIVE;
            case StreamDeclarationError.ProducerVersionLatest _ -> RULE_PRODUCER_VERSION_EXACT;
            case StreamDeclarationError.PartitionsOverCeiling _ -> RULE_PARTITIONS_OVER_CEILING;
            case StreamDeclarationError.ReplicationRefused refused -> replicationRule(refused.cause());
            case StreamDeclarationError.UnknownStreamKeys _ -> RULE_UNKNOWN_STREAM_KEY;
            case StreamDeclarationError.NotAnInteger _ -> RULE_STREAM_KEY_INVALID;
            case StreamDeclarationError.MalformedValue _ -> RULE_STREAM_KEY_INVALID;
            case StreamDeclarationError.ValueOverflows _ -> RULE_STREAM_KEY_INVALID;
            case StreamDeclarationError.ValueOutOfRange _ -> RULE_STREAM_KEY_INVALID;
            case StreamDeclarationError.RetentionUndeclared _ -> RULE_RETENTION_UNDECLARED;
            case StreamDeclarationError.RetentionCountOnly _ -> RULE_RETENTION_COUNT_ONLY;
            case StreamDeclarationError.HotWindowBelowSealRuns _ -> RULE_HOT_WINDOW_BELOW_SEAL_RUNS;
            case StreamDeclarationError.HotWindowBelowMaxEvent _ -> RULE_HOT_WINDOW_BELOW_MAX_EVENT;
            case StreamDeclarationError.RetentionShareTooSmall _ -> RULE_RETENTION_SHARE_TOO_SMALL;
            case StreamDeclarationError.RetentionCountUnindexable _ -> RULE_RETENTION_COUNT_UNINDEXABLE;
            case StreamDeclarationError.NotYetAvailable _ -> RULE_NOT_YET_AVAILABLE;
            case StreamDeclarationError.UntilConsumedUncapped _ -> RULE_UNTIL_CONSUMED_UNCAPPED;
            case StreamDeclarationError.UntilConsumedModeAll _ -> RULE_UNTIL_CONSUMED_MODE_ALL;
            case StreamDeclarationError.UntilConsumedUnsupported _ -> RULE_UNTIL_CONSUMED_UNSUPPORTED;
            case StreamDeclarationError.GroupIdleExpiryWithoutUntilConsumed _ -> RULE_GROUP_IDLE_EXPIRY_WITHOUT_UNTIL_CONSUMED;
            case StreamDeclarationError.ConflictingDeclarationModels _ -> RULE_CONFLICTING_DECLARATION_MODELS;
            case ResourceAddressError.General address -> addressRule(address);
            case ResourceVersionError _ -> RULE_VERSION_FORMAT_INVALID;
            case StreamVersionSpecError _ -> RULE_VERSION_FORMAT_INVALID;
            default -> RULE_STREAM_RESOURCE_INVALID;
        };
    }

    private static String replicationRule(Cause cause) {
        return cause instanceof ReplicationFactorsError.ExceedsCoreCount
               ? RULE_REPLICATION_EXCEEDS_CORE_COUNT
               : RULE_REPLICATION_POLICY_INVALID;
    }

    /// #1377: the alias of an OWNED section names the stream the blueprint creates, so it must be a valid
    /// [ResourceName]. The parser never checked it; `BlueprintService` then lost the binding silently and the
    /// slice failed at load with `UnboundStreamAlias`. Reported under [#RULE_STREAM_NAME_INVALID] (or the
    /// reserved-name variant of it), like a source address whose name part is refused.
    private static void guardOwnedName(String alias, List<StreamValidationFailure> failures) {
        ResourceName.resourceName(alias).onFailure(cause -> failures.add(ownedNameFailure(alias, cause)));
    }

    static StreamValidationFailure ownedNameFailure(String alias, Cause cause) {
        return StreamValidationFailure.streamValidationFailure("[streams." + alias + "]",
                                                               RULE_STREAM_NAME_INVALID,
                                                               "Stream resource '" + alias + "': ",
                                                               cause);
    }

    /// #1564 R7: an owned stream whose `replication_factor` exceeds the cluster's DESIRED core count could never
    /// hold its copies; the section is rejected, named by rule, like any other per-section refusal.
    private static void guardCoreCount(String alias,
                                       StreamConfig config,
                                       ReplicationContext replication,
                                       List<StreamValidationFailure> failures) {
        config.replication()
              .withinCoreCount(replication.desiredCoreCount())
              .onFailure(cause -> failures.add(coreCountFailure(alias, cause)));
    }

    static StreamValidationFailure coreCountFailure(String alias, Cause cause) {
        return StreamValidationFailure.streamValidationFailure("[streams." + alias + "]",
                                                               RULE_REPLICATION_EXCEEDS_CORE_COUNT,
                                                               "Stream resource '" + alias + "': ",
                                                               cause);
    }

    /// #1564: the replication warnings of every ACCEPTED owned section, one [StreamValidationWarning] each, keyed by
    /// the warning's code — the deploy response reports them to the operator (owner ruling: LOUD warnings).
    private static void collectReplicationWarnings(Map<String, StreamResource> accepted,
                                                   Option<String> resourcesConfig,
                                                   ReplicationContext replication,
                                                   List<StreamValidationWarning> warnings) {
        resourcesConfig.onPresent(toml -> StreamConfigParser.replicationWarnings(toml,
                                                                                 replication.defaults())
                                                            .forEach((alias, raised) -> reportIfAccepted(alias,
                                                                                                         raised,
                                                                                                         accepted,
                                                                                                         warnings)));
    }

    private static void reportIfAccepted(String alias,
                                         List<ReplicationWarning> raised,
                                         Map<String, StreamResource> accepted,
                                         List<StreamValidationWarning> warnings) {
        Option.option(accepted.get(alias))
              .filter(StreamResource.Owned.class::isInstance)
              .map(StreamResource.Owned.class::cast)
              .onPresent(owned -> raised.forEach(warning -> warnings.add(StreamValidationWarning.streamValidationWarning("[streams." + alias
                                                                                                                        + "]",
                                                                                                                         warning.code(),
                                                                                                                         warning.message("stream '" + alias
                                                                                                                                        + "'",
                                                                                                                                         owned.config()
                                                                                                                                              .replication())))));
    }

    /// S2a1-6c: the declaration warnings of every ACCEPTED owned section ([#declarationWarnings]), beside the replication ones.
    private static void collectDeclarationWarnings(Map<String, StreamResource> accepted,
                                                   Option<String> resourcesConfig,
                                                   ReplicationContext replication,
                                                   List<StreamValidationWarning> warnings) {
        resourcesConfig.onPresent(toml -> warnings.addAll(declarationWarnings(accepted, toml, replication.defaults())));
    }

    /// The declaration warnings (the hot-window clamp, `all` with `max_count`) of the owned sections of `toml` that are in
    /// `accepted`, one [StreamValidationWarning] each: the field is the section, the rule the warning's code (these are not
    /// operator warning codes). Public so the mapping is pinned on its own: until S2a3 and S2b wire `[retention]` and `[hot]`,
    /// the inert gate rejects every stream that can raise one, so no deploy reaches this with a warning yet.
    static List<StreamValidationWarning> declarationWarnings(Map<String, StreamResource> accepted,
                                                             String toml,
                                                             ReplicationFactors defaults) {
        return StreamConfigParser.declarationWarnings(toml, defaults)
                                 .entrySet()
                                 .stream()
                                 .sorted(Map.Entry.comparingByKey())
                                 .filter(entry -> acceptedOwned(accepted,
                                                                entry.getKey()))
                                 .flatMap(entry -> entry.getValue()
                                                        .stream()
                                                        .map(warning -> StreamValidationWarning.streamValidationWarning("[streams." + entry.getKey()
                                                                                                                       + "]",
                                                                                                                        warning.code(),
                                                                                                                        warning.message())))
                                 .toList();
    }

    private static boolean acceptedOwned(Map<String, StreamResource> accepted, String alias) {
        return Option.option(accepted.get(alias))
                     .filter(StreamResource.Owned.class::isInstance)
                     .isPresent();
    }

    private static String addressRule(ResourceAddressError.General address) {
        return switch (address) {
            case NULL_VALUE, BLANK_VALUE, WRONG_FORMAT -> RULE_SOURCE_ADDRESS_INVALID;
            case NAMESPACE_INVALID -> RULE_NAMESPACE_INVALID;
            case NAMESPACE_RESERVED_FOR_APPS -> RULE_NAMESPACE_RESERVED;
            case NAME_INVALID, NAME_RESERVED -> RULE_STREAM_NAME_INVALID;
        };
    }

    /// #576: a blueprint's `[streams.X]`/`[streams.X.consumers.Y]` config parses and diffs cleanly,
    /// then most of it never reaches the runtime — a stream's segments always go through one
    /// unencrypted, uncompressed sink, and a declarative consumer always runs with the hardcoded
    /// [ConsumerConfig#consumerConfig(String)] defaults, because [StreamConfigParser#parseConsumers]
    /// has no production caller. Rather than accept a key that silently does nothing, reject it here
    /// — mirroring [org.pragmatica.aether.config.cluster.ClusterBootstrapConfigValidator]'s `PF-25`
    /// (#575) treatment of `[operations.auto_heal] enabled`. Only non-default values are rejected: a
    /// key that happens to equal the hardcoded default does not assert anything false, even though it
    /// is equally inert. #1262 adds `consistency = strong`: `ConsensusPublishPath` has no production
    /// caller, so the declared guarantee cannot be honoured on any write path.
    private static void guardInertConfig(Map<String, StreamResource> resources,
                                         Option<String> resourcesConfig,
                                         List<StreamValidationFailure> failures) {
        resources.forEach((alias, resource) -> {
            if (resource instanceof StreamResource.Owned owned) {
                guardOwnedName(alias, failures);
                guardStreamConfig(alias, owned.config(), failures);
                resourcesConfig.onPresent(toml -> guardDeclarationTables(alias, toml, failures));
                resourcesConfig.onPresent(toml -> guardConsumerConfigs(alias, toml, failures));
            }
        });
    }

    /// The inert stream keys of [InertKeyRules], the table the activation binder refuses by as well (#2201 E-02).
    private static void guardStreamConfig(String alias, StreamConfig config, List<StreamValidationFailure> failures) {
        var field = "[streams." + alias + "]";

        InertKeyRules.inertStreamKeys(config).forEach(inert -> failures.add(inertFailure(field,
                                                                                         RULE_INERT_STREAM_CONFIG,
                                                                                         inert)));
    }

    /// #3334: the keys of an inert storage-declaration sub-section ([InertKeyRules#inertDeclarationKeys]), read from the
    /// alias's section of the TOML text the parser read, so deploy refuses what activation refuses over the provider view.
    private static void guardDeclarationTables(String alias, String toml, List<StreamValidationFailure> failures) {
        var field = "[streams." + alias + "]";

        inertDeclarationKeys(alias, toml).forEach(inert -> failures.add(inertFailure(field,
                                                                                     RULE_INERT_STREAM_CONFIG,
                                                                                     inert)));
    }

    /// Design-out, not a dropped failure: the alias exists only because this text parsed, so the parse cannot fail here and
    /// the empty fallback is unreachable.
    private static List<InertKeyRules.InertKey> inertDeclarationKeys(String alias, String toml) {
        return TomlParser.parse(toml)
                         .map(doc -> InertKeyRules.inertDeclarationKeys(StreamSection.tomlSection(doc,
                                                                                                  STREAMS_SECTION_PREFIX + alias,
                                                                                                  alias)))
                         .or(List.of());
    }

    /// A consumer key the parser refuses (#1549: `checkpoint_interval` that is not a duration of at least 1 ms)
    /// rejects the section under the same per-cause rule as a stream key, instead of throwing out of validation.
    private static void guardConsumerConfigs(String alias, String toml, List<StreamValidationFailure> failures) {
        StreamConfigParser.parseConsumers(toml, alias)
                          .onFailure(cause -> failures.add(consumerFailure(alias, cause)))
                          .onSuccess(consumers -> consumers.forEach((group, config) -> guardConsumerConfig(alias,
                                                                                                           group,
                                                                                                           config,
                                                                                                           failures)));
    }

    static StreamValidationFailure consumerFailure(String alias, Cause cause) {
        return StreamValidationFailure.streamValidationFailure("[streams." + alias + "]", ruleFor(cause), cause);
    }

    private static void guardConsumerConfig(String alias,
                                            String group,
                                            ConsumerConfig config,
                                            List<StreamValidationFailure> failures) {
        var field = "[streams." + alias + ".consumers." + group + "]";

        InertKeyRules.inertConsumerKeys(config).forEach(inert -> failures.add(inertFailure(field,
                                                                                           RULE_INERT_CONSUMER_CONFIG,
                                                                                           inert)));
    }

    /// An inert key's message is the table's own wording (the key names and the rule), a schema-only text no throwable supplies:
    /// `InertKey` is a value record, so the failure keeps it in both texts (#4080, form c).
    private static StreamValidationFailure inertFailure(String field, String rule, InertKeyRules.InertKey inert) {
        return StreamValidationFailure.streamValidationFailure(field, rule, inert.message());
    }

    /// Spec §11.1.3 multi-version warning: when a blueprint declares two or more
    /// `(stream, distinct-version)` pairs sharing the same alias **and** at least one declaration
    /// resolved its version from a default (no explicit `version` field), recommend an explicit
    /// pin. Implemented at the (alias, version-spec) level since this validator runs over a single
    /// blueprint's resources.toml. Cross-blueprint multi-version is a cluster-state concern handled
    /// by the registry, not here.
    private static void collectMultiVersionWarnings(Map<String, StreamResource> resources,
                                                    Option<String> resourcesConfig,
                                                    Map<String, String> roleHints,
                                                    List<StreamValidationWarning> warnings) {
        var explicitVersionAliases = collectExplicitVersionAliases(resourcesConfig);
        var byAlias = groupByAlias(resources);

        byAlias.forEach((alias, entries) -> {
            if (entries.size() <= 1) {
                return;
            }

            var anyDefaulted = entries.stream()
                                      .anyMatch(spec -> !explicitVersionAliases.contains(alias));

            if (anyDefaulted) {
                warnings.add(StreamValidationWarning.streamValidationWarning("[streams." + alias + "]",
                                                                             RULE_VERSION_PIN_RECOMMENDED,
                                                                             "Stream '" + alias
                                                                            + "' has multiple version declarations and at least one omits "
                                                                            + "'version'; pin every declaration explicitly per spec §11.1.3"));
            }
        });
        unused(roleHints);
    }

    /// `roleHints` is reserved for future cross-namespace warnings (e.g., consumer with mismatched
    /// inferred-vs-explicit role). Currently used only by the parser; the warning pass is a
    /// no-op on it. Kept on the signature so the wiring stays stable when those rules land.
    @Contract
    private static void unused(Map<String, String> roleHints) {
        // No-op consume: roleHints is reserved for future cross-namespace warning rules; the
        // current pass deliberately does nothing with it (see method doc). Referencing it keeps
        // the parameter live without a guard that would contradict the documented no-op contract.
        Option.option(roleHints);
    }

    private static Set<String> collectExplicitVersionAliases(Option<String> resourcesConfig) {
        return resourcesConfig.map(StreamResourceValidator::scanExplicitVersionAliases)
                              .or(Set.of());
    }

    private static Set<String> scanExplicitVersionAliases(String toml) {
        var aliases = new LinkedHashSet<String>();
        var currentAlias = new StringBuilder();
        var aliasActive = false;

        for (var rawLine : toml.split("\n")) {
            var line = rawLine.trim();

            if (line.startsWith("[streams.")) {
                aliasActive = parseAliasHeader(line, currentAlias);
                continue;
            }

            if (line.startsWith("[")) {
                aliasActive = false;
                continue;
            }

            if (aliasActive && line.startsWith("version")) {
                aliases.add(currentAlias.toString());
            }
        }

        return Set.copyOf(aliases);
    }

    private static boolean parseAliasHeader(String line, StringBuilder out) {
        var inner = line.substring(1, line.length() - 1).trim();

        if (!inner.startsWith("streams.")) {
            return false;
        }

        var alias = inner.substring("streams.".length());

        if (alias.contains(".")) {
            return false;
        }

        out.setLength(0);
        out.append(alias);

        return true;
    }

    private static Map<String, List<StreamVersionSpec>> groupByAlias(Map<String, StreamResource> resources) {
        var byAlias = new HashMap<String, List<StreamVersionSpec>>();

        resources.forEach((alias, resource) -> versionSpecOf(resource).onPresent(spec -> byAlias.computeIfAbsent(alias,
                                                                                                                 _ -> new ArrayList<>())
                                                                                                .add(spec)));

        return byAlias;
    }

    private static Option<StreamVersionSpec> versionSpecOf(StreamResource resource) {
        return switch (resource) {
            case StreamResource.Owned owned -> Option.some(owned.version());
            case StreamResource.External _ -> Option.none();
        };
    }

    /// Defensive double-check of the spec §4.3 reserved-namespace rule. The address parser already
    /// enforces this; this hook keeps the runtime gate explicit per spec §15.1.
    static boolean isReservedNamespace(String namespace) {
        return ResourceAddress.isReservedNamespace(namespace);
    }

    record unused() implements StreamResourceValidator {}

    /// Convenience constructor for the no-role-hints case (legacy DSL path / tests). Resolves replication against
    /// the BUILT-IN defaults: production deploys go through [#partition] with the committed cluster context.
    static Result<ValidatedStreamResources> validate(Option<String> resourcesConfig, Artifact blueprintArtifact) {
        return validate(resourcesConfig, blueprintArtifact, Map.of(), ReplicationContext.BUILT_IN);
    }

    /// Convenience: project resources only when the validator is being used purely for the parsed
    /// map (validate route).
    static Result<Map<String, StreamResource>> validateResources(Option<String> resourcesConfig,
                                                                 Artifact blueprintArtifact,
                                                                 Map<String, String> roleHints) {
        return validate(resourcesConfig, blueprintArtifact, roleHints, ReplicationContext.BUILT_IN).map(ValidatedStreamResources::resources);
    }

    /// Mutating helper retained for the per-warning-aggregation contract used by the orchestrator.
    /// Kept package-private so test code can exercise the warning collector in isolation if needed.
    static List<StreamValidationWarning> emptyWarnings() {
        return new ArrayList<>();
    }

    /// Helper for tests that need to flatten a CompositeCause for assertion convenience without
    /// reaching into Pragmatica internals.
    static List<StreamValidationFailure> flattenFailures(Cause cause) {
        var collected = new LinkedHashMap<String, StreamValidationFailure>();

        flattenInto(cause, collected);

        return List.copyOf(collected.values());
    }

    private static void flattenInto(Cause cause, Map<String, StreamValidationFailure> sink) {
        switch (cause) {
            case StreamValidationFailures composite -> composite.failures().forEach(failure -> sink.putIfAbsent(failure.field()
                                                                                                               + "::" + failure.rule(),
                                                                                                                failure));
            case StreamValidationFailure failure -> sink.putIfAbsent(failure.field() + "::" + failure.rule(),
                                                                     failure);
            case CompositeCause composite -> composite.stream().forEach(inner -> flattenInto(inner, sink));
            default -> {
                var fallback = StreamValidationFailure.streamValidationFailure("[streams]",
                                                                               "stream-resource-invalid",
                                                                               cause);

                sink.putIfAbsent(fallback.field() + "::" + fallback.rule(),
                                 fallback);
            }
        }
    }
}
