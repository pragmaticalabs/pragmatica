// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.stream.Stream;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.zip.ZipInputStream;

import org.pragmatica.aether.slice.ReplicationWarning;
import org.pragmatica.lang.Contract;
import org.pragmatica.utility.warning.OperatorWarningCode;
import org.pragmatica.utility.warning.OperatorWarningSink;
import org.pragmatica.utility.warning.OperatorWarnings;
import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.slice.SliceStore;
import org.pragmatica.aether.slice.blueprint.Blueprint;
import org.pragmatica.aether.slice.blueprint.BlueprintArtifact;
import org.pragmatica.aether.slice.blueprint.BlueprintArtifactParser;
import org.pragmatica.aether.slice.blueprint.BlueprintExpander;
import org.pragmatica.aether.slice.blueprint.BlueprintId;
import org.pragmatica.aether.slice.blueprint.BlueprintParser;
import org.pragmatica.aether.slice.blueprint.ExpandedBlueprint;
import org.pragmatica.aether.slice.blueprint.MigrationEntry;
import org.pragmatica.aether.slice.blueprint.ExpanderError;
import org.pragmatica.aether.slice.blueprint.PubSubValidator;
import org.pragmatica.aether.slice.blueprint.RoutePrefixCollisionValidator;
import org.pragmatica.aether.slice.blueprint.ResolvedSlice;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.AppBlueprintKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.BlueprintStreamBindingsKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.DeploymentOutcomeKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SchemaVersionKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.AppBlueprintValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.BlueprintStreamBindingsValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.BlueprintStreamBindingsValue.NamedAddress;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeclaredRoute;
import org.pragmatica.aether.slice.kvstore.AetherValue.SchemaStatus;
import org.pragmatica.aether.slice.kvstore.AetherValue.SchemaVersionValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.StreamConfigValue;
import org.pragmatica.aether.slice.StreamConfig;
import org.pragmatica.aether.slice.resource.ResourceAddress;
import org.pragmatica.aether.slice.stream.StreamResource;
import org.pragmatica.aether.slice.stream.StreamVersionSpec;
import org.pragmatica.aether.slice.blueprint.BlueprintNamespace;
import org.pragmatica.aether.deployment.schema.SchemaError;
import org.pragmatica.aether.deployment.validation.ConfigSectionPreflightValidator;
import org.pragmatica.aether.deployment.validation.ConfigSectionPreflightValidator.SliceJar;
import org.pragmatica.aether.deployment.validation.StreamResourceValidator;
import org.pragmatica.aether.deployment.validation.TopicTierPreflight;
import org.pragmatica.aether.deployment.validation.ReplicationPreflight;
import org.pragmatica.aether.deployment.validation.StreamValidationWarning;
import org.pragmatica.aether.slice.ReplicationContext;
import org.pragmatica.aether.slice.kvstore.AetherValue.ClusterConfigValue;
import org.pragmatica.aether.deployment.validation.StreamValidationFailure;
import org.pragmatica.aether.deployment.validation.StreamValidationFailures;
import org.pragmatica.aether.slice.repository.Location;
import org.pragmatica.aether.slice.repository.Repository;
import org.pragmatica.aether.slice.topology.SliceTopology;
import org.pragmatica.aether.slice.topology.TopologyParser;
import org.pragmatica.aether.resource.artifact.ArtifactStore;
import org.pragmatica.cluster.node.ClusterNode;
import org.pragmatica.cluster.state.kvstore.DecidedWrite;
import org.pragmatica.cluster.state.kvstore.DecidedWrite.Decision;
import org.pragmatica.cluster.state.kvstore.EnsureWrite;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVCommand.Put;
import org.pragmatica.cluster.state.kvstore.KVCommand.Remove;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.config.ConfigurationProvider;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Functions.Fn1;
import org.pragmatica.lang.Functions.Fn2;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.utils.Causes;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


public interface BlueprintService {
    /// #1336: the answer carries the stream declarations the publish did not bind, by field and rule —
    /// see [PublishedBlueprint]. A rule whose violation leaves nothing to bind fails the publish instead
    /// ([org.pragmatica.aether.deployment.validation.StreamResourceValidator#partition]).
    Promise<PublishedBlueprint> publish(String dsl);
    Promise<PublishedBlueprint> publishFromArtifact(String artifactCoords);
    /// Publish an artifact-based blueprint with explicit register-only semantics.
    /// When `registerOnly == true`, the blueprint definition is stored in KV (so the
    /// strategy-based deploy can later locate the upgrade target), but the
    /// `SliceTargetValue` Put that would activate the new version is suppressed by
    /// `ClusterDeploymentState.handleAppBlueprintChange` when an existing
    /// `SliceTargetValue` already pins the slice to a different (active) version.
    /// First-ever publish for a slice still bootstraps the `SliceTargetValue`
    /// (register-only cannot suppress fresh-slice bootstrap).
    /// When `registerOnly == false`, behaves as the default `publishFromArtifact` —
    /// the new version is immediately activated.
    Promise<PublishedBlueprint> publishFromArtifact(String artifactCoords, boolean registerOnly);

    /// #834: `force` lets a publish declare a version above a schema record an operator left by undo or baseline, which re-applies
    /// the versions the operator removed or skipped; without it such a publish is refused
    /// ([org.pragmatica.aether.deployment.schema.SchemaError.RepublishWouldReapply], 409). An implementation that does not guard
    /// ignores `force`.
    default Promise<PublishedBlueprint> publishFromArtifact(String artifactCoords,
                                                            boolean registerOnly,
                                                            boolean force) {
        return publishFromArtifact(artifactCoords, registerOnly);
    }

    Option<ExpandedBlueprint> get(BlueprintId id);
    /// Durable terminal outcome of `id`'s last deployment attempt (#759 review, BLOCKING 3). Bounded
    /// to exactly one record per blueprint id: the FSM writes via `KVCommand.Put` at
    /// `AetherKey.DeploymentOutcomeKey.deploymentOutcomeKey(id)`, and a Put at the same key replaces
    /// the prior value — subject, since #805 item 2, to the `VersionFenced` successor check, which
    /// rejects a Put built on a stale read rather than letting it overwrite. The store therefore holds
    /// only the latest outcome — cardinality is the number of
    /// distinct blueprint ids ever deployed, not the number of attempts. Survives
    /// `unloadBlueprintSlices`'s ALL_OR_NOTHING rollback, which removes only `AppBlueprintKey`, never
    /// this key — the intended read path for the node's blueprint-status route after a rollback
    /// leaves `get(id)` empty while this stays populated.
    ///
    /// #760/#724 review round 2 item i: `Option.empty()` conflates four distinct situations a caller
    /// (e.g. the blueprint-status API route) cannot tell apart from this return value alone:
    ///
    ///   1. **Never deployed** — `id` has never been published/deployed; no attempt was ever made.
    ///   2. **In flight, progressing normally** — a deployment is underway right now and has not yet
    ///      reached a terminal transition; an outcome will land once it does.
    ///   3. **Orphaned by a crash** — the FSM host crashed before issuing the terminal
    ///      `submitBatch`/`apply` call, so no `DeploymentOutcomeKey` entry was ever written; nothing
    ///      further will happen without operator intervention (e.g. a redeploy), but the record looks
    ///      identical to case 2.
    ///   4. **Stuck, never resolving** — no crash occurred, but the FSM is waiting on an event (e.g. a
    ///      `NodeArtifactPutReceived`) that never arrives, so it never reaches a terminal transition
    ///      either; also indistinguishable from case 2 by this method alone.
    ///
    /// A caller needing to tell "will complete soon" (case 2) apart from "permanently stuck, needs
    /// intervention" (cases 3-4) must consult additional state — e.g. `get(id)`'s presence plus how
    /// long the blueprint has been in that state — `outcome()` alone cannot make that distinction.
    ///
    /// #759 review, BLOCKING 3 (fix): `publishFromArtifact` bundles a `KVCommand.Remove` of this key
    /// into the SAME consensus batch as the `AppBlueprintKey` Put that starts the new attempt, so the
    /// two land atomically. This closes the retry gap above case 2: before this fix, publishing a new
    /// attempt of an `id` that had already reached a terminal FAILED/ROLLED_BACK outcome left the STALE
    /// prior record in place until the new attempt's own terminal write, so a caller polling mid-flight
    /// saw the LAST attempt's failure while the new one was actively converging. The guarantee is now:
    /// at any instant, `id` is either in flight with `outcome(id)` empty, or terminal with exactly one
    /// record for the CURRENT attempt — never in flight while this method still reports a previous
    /// attempt's result. This does not resolve cases 3-4 above; it only ensures case 2 is never
    /// confused with a stale case-3/4-shaped terminal record from an earlier attempt of the same id.
    ///
    /// #759 review round 2, BLOCKING 1/2 (scope extended): the same-batch Remove above originally
    /// covered only `buildAllCommands` (`publishFromArtifact`). Two other live paths write or remove
    /// `AppBlueprintKey` without going through it — DSL `publish(String)` (`SliceRoutes.handleBlueprint`)
    /// via `storeBlueprintWithKey`, and `delete(id)` via `removeFromStore` — and both left the same
    /// stale-outcome gap open (a deleted id's outcome record never clears at all, since nothing ever
    /// writes that id's `AppBlueprintKey` again to trigger it). Both methods now bundle the same
    /// `DeploymentOutcomeKey` Remove into their own single-`apply` batch, so the guarantee above holds
    /// for all three ways `AppBlueprintKey` changes on a live path: `publishFromArtifact`, DSL
    /// `publish`, and `delete`. [mechanism: same-batch `cluster.apply` in `buildAllCommands`,
    /// `storeBlueprintWithKey`, `removeFromStore`]
    ///
    /// **Scope — one documented exception:** `ClusterDeploymentState.restorePreviousBlueprint`. An
    /// ALL_OR_NOTHING rollback with a previous blueprint re-Puts `previous.id()`'s `AppBlueprintKey`
    /// (making it live again) in the SAME batch as a ROLLED_BACK outcome Put keyed by `inflight.id()`
    /// — the FAILING id, not `previous.id()`. `previous.id()`'s own `DeploymentOutcomeKey` is
    /// untouched by that batch, and `restoringBlueprints` suppresses `previous.id()`'s normal
    /// in-flight FSM tracking while the restore is pending, so no later terminal write ever
    /// supersedes whatever `outcome(previous.id())` already held from an earlier deployment attempt
    /// of that same id. A restored blueprint can therefore be live and actively serving while
    /// `outcome(previous.id())` still reports a stale, unrelated-in-time terminal record — this is
    /// the same recovery shape as cases 3-4 above: an operator (or caller) must consult
    /// `get(previous.id())`'s presence alongside this method, not this method alone. [mechanism:
    /// `ClusterDeploymentState.restorePreviousBlueprint` / `rolledBackOutcomeCommand` keys the
    /// outcome Put on `inflight.id()`, never `previous.id()`; `restoringBlueprints` gates the
    /// in-flight-tracking checks that would otherwise produce a new terminal write for `previous.id()`]
    Option<AetherValue.DeploymentOutcomeValue> outcome(BlueprintId id);
    /// #972 — [#outcome] attributed to the committed blueprint. The record when it closes the attempt of
    /// the committed `AppBlueprintValue`, or when no blueprint is committed (rolled back or deleted, the
    /// case [#outcome]'s rollback paragraph describes); EMPTY when it closes an EARLIER attempt of a
    /// blueprint that has since been published again. That earlier attempt's FAILED or ROLLED_BACK says
    /// nothing about the live deployment, and reporting it against the live blueprint is the "healthy
    /// deployment reported as the previous attempt's failure" #972 names.
    Option<AetherValue.DeploymentOutcomeValue> attributedOutcome(BlueprintId id);
    List<ExpandedBlueprint> list();
    Promise<Unit> delete(BlueprintId id);
    Result<Blueprint> validate(String dsl);

    /// #811: [#validate] plus everything a publish would refuse BEFORE it stores anything: the blueprint's slices are
    /// expanded from the repository and run through the same preflight as [#publish] (pub/sub, topic tier, route
    /// collisions, config sections including topic sections, replication, and the `resources.toml` stream gates, #3273). Nothing is stored. The default answers what
    /// [#validate] answers, for implementations with no repository to expand against.
    default Promise<Blueprint> validateDeployable(String dsl) {
        return validate(dsl).async();
    }

    Cause ARTIFACT_STORE_NOT_CONFIGURED = Causes.cause("ArtifactStore not configured");

    static BlueprintService blueprintService(ClusterNode<KVCommand<AetherKey>> cluster,
                                             KVStore<AetherKey, AetherValue> store,
                                             Repository repository,
                                             ArtifactStore artifactStore,
                                             Option<ConfigurationProvider> nodeComposite) {
        return blueprintService(cluster, store, repository, artifactStore, nodeComposite, OperatorWarningSink.logOnly());
    }

    /// The node's factory: deploy warnings are raised through `operatorWarnings` as `deploy-warning` operator
    /// warnings (#1564 / #1617), so they reach the cluster event log as well as the WARN log and the response.
    static BlueprintService blueprintService(ClusterNode<KVCommand<AetherKey>> cluster,
                                             KVStore<AetherKey, AetherValue> store,
                                             Repository repository,
                                             ArtifactStore artifactStore,
                                             Option<ConfigurationProvider> nodeComposite,
                                             OperatorWarningSink operatorWarnings) {
        return blueprintService(cluster, store, repository, artifactStore, nodeComposite, operatorWarnings, false);
    }

    /// `routeVersionInHeader`: the cluster mounts versioned routes in HEADER mode (#198), where a route's `/v{N}` path segment is
    /// not part of its mounted path; blueprint admission needs it to tell the same route from different ones (#1206).
    static BlueprintService blueprintService(ClusterNode<KVCommand<AetherKey>> cluster,
                                             KVStore<AetherKey, AetherValue> store,
                                             Repository repository,
                                             ArtifactStore artifactStore,
                                             Option<ConfigurationProvider> nodeComposite,
                                             OperatorWarningSink operatorWarnings,
                                             boolean routeVersionInHeader) {
        return blueprintService(cluster,
                                store,
                                repository,
                                artifactStore,
                                nodeComposite,
                                operatorWarnings,
                                routeVersionInHeader,
                                false);
    }

    /// `recordsApply`: the FSM2 engine is running (phase-3 design 8.3 B17, Q8), so the publish batch also opens the apply record
    /// (`DeploymentApplyKey`), which the cluster FSM completes with SUCCEEDED; the publish confirms it landed.
    static BlueprintService blueprintService(ClusterNode<KVCommand<AetherKey>> cluster,
                                             KVStore<AetherKey, AetherValue> store,
                                             Repository repository,
                                             ArtifactStore artifactStore,
                                             Option<ConfigurationProvider> nodeComposite,
                                             OperatorWarningSink operatorWarnings,
                                             boolean routeVersionInHeader,
                                             boolean recordsApply) {
        return new BlueprintServiceInstance(cluster,
                                            store,
                                            repository,
                                            Option.some(artifactStore),
                                            nodeComposite,
                                            operatorWarnings,
                                            routeVersionInHeader,
                                            recordsApply);
    }

    static BlueprintService blueprintService(ClusterNode<KVCommand<AetherKey>> cluster,
                                             KVStore<AetherKey, AetherValue> store,
                                             Repository repository,
                                             ArtifactStore artifactStore) {
        return new BlueprintServiceInstance(cluster,
                                            store,
                                            repository,
                                            Option.some(artifactStore),
                                            Option.empty(),
                                            OperatorWarningSink.logOnly());
    }

    /// No artifact store; deploy warnings raised through `operatorWarnings` (#1564 / #1617).
    static BlueprintService blueprintService(ClusterNode<KVCommand<AetherKey>> cluster,
                                             KVStore<AetherKey, AetherValue> store,
                                             Repository repository,
                                             OperatorWarningSink operatorWarnings) {
        return new BlueprintServiceInstance(cluster, store, repository, Option.empty(), Option.empty(), operatorWarnings);
    }

    /// No artifact store, the apply record on or off (phase-3 design 8.3 B17): for the engine the node runs.
    static BlueprintService blueprintService(ClusterNode<KVCommand<AetherKey>> cluster,
                                             KVStore<AetherKey, AetherValue> store,
                                             Repository repository,
                                             boolean recordsApply) {
        return new BlueprintServiceInstance(cluster,
                                            store,
                                            repository,
                                            Option.empty(),
                                            Option.empty(),
                                            OperatorWarningSink.logOnly(),
                                            false,
                                            recordsApply);
    }

    static BlueprintService blueprintService(ClusterNode<KVCommand<AetherKey>> cluster,
                                             KVStore<AetherKey, AetherValue> store,
                                             Repository repository) {
        return new BlueprintServiceInstance(cluster,
                                            store,
                                            repository,
                                            Option.empty(),
                                            Option.empty(),
                                            OperatorWarningSink.logOnly());
    }

    static int extractVersionNumber(String filename) {
        var underscoreIdx = filename.indexOf("__");

        if (underscoreIdx <= 1) {
            return 0;
        }

        var numPart = filename.substring(1, underscoreIdx);

        return Result.lift1(Causes::fromThrowable, Integer::parseInt, numPart).or(0);
    }
}

@SuppressWarnings({"JBCT-SEQ-01", "JBCT-UTIL-02"})
class BlueprintServiceInstance implements BlueprintService {
    private static final Logger log = LoggerFactory.getLogger(BlueprintServiceInstance.class);
    private static final String SLICE_RESOURCES_TOML = "META-INF/resources.toml";
    private static final String RULE_CONFLICTING_STREAM_DECLARATION = "conflicting-stream-declaration";

    private final ClusterNode<KVCommand<AetherKey>> cluster;
    private final KVStore<AetherKey, AetherValue> store;
    private final Repository repository;
    private final Option<ArtifactStore> artifactStore;
    private final Option<ConfigurationProvider> nodeComposite;
    private final OperatorWarningSink operatorWarnings;
    private final boolean routeVersionInHeader;
    private final boolean recordsApply;

    BlueprintServiceInstance(ClusterNode<KVCommand<AetherKey>> cluster,
                             KVStore<AetherKey, AetherValue> store,
                             Repository repository,
                             Option<ArtifactStore> artifactStore,
                             Option<ConfigurationProvider> nodeComposite,
                             OperatorWarningSink operatorWarnings) {
        this(cluster, store, repository, artifactStore, nodeComposite, operatorWarnings, false);
    }

    BlueprintServiceInstance(ClusterNode<KVCommand<AetherKey>> cluster,
                             KVStore<AetherKey, AetherValue> store,
                             Repository repository,
                             Option<ArtifactStore> artifactStore,
                             Option<ConfigurationProvider> nodeComposite,
                             OperatorWarningSink operatorWarnings,
                             boolean routeVersionInHeader) {
        this(cluster, store, repository, artifactStore, nodeComposite, operatorWarnings, routeVersionInHeader, false);
    }

    BlueprintServiceInstance(ClusterNode<KVCommand<AetherKey>> cluster,
                             KVStore<AetherKey, AetherValue> store,
                             Repository repository,
                             Option<ArtifactStore> artifactStore,
                             Option<ConfigurationProvider> nodeComposite,
                             OperatorWarningSink operatorWarnings,
                             boolean routeVersionInHeader,
                             boolean recordsApply) {
        this.recordsApply = recordsApply;
        this.routeVersionInHeader = routeVersionInHeader;
        this.cluster = cluster;
        this.store = store;
        this.repository = repository;
        this.artifactStore = artifactStore;
        this.nodeComposite = nodeComposite;
        this.operatorWarnings = operatorWarnings;
    }

    @Override
    public Promise<PublishedBlueprint> publish(String dsl) {
        return BlueprintParser.parse(dsl)
                              .mapError(BlueprintRejected.FACTORY)
                              .async()
                              .flatMap(blueprint -> BlueprintExpander.expand(blueprint, repository))
                              .flatMap(this::validatePubSub)
                              .flatMap(this::storeBlueprint)
                              .onSuccess(this::raiseDeployWarnings)
                              .onFailure(cause -> log.warn("Failed to publish blueprint: {}",
                                                           cause.message()));
    }

    @Override
    public Promise<PublishedBlueprint> publishFromArtifact(String artifactCoords) {
        return publishFromArtifact(artifactCoords, false);
    }

    @Override
    public Promise<PublishedBlueprint> publishFromArtifact(String artifactCoords, boolean registerOnly) {
        return publishFromArtifact(artifactCoords, registerOnly, false);
    }

    @Override
    public Promise<PublishedBlueprint> publishFromArtifact(String artifactCoords, boolean registerOnly, boolean force) {
        var parsed = parseArtifactWithClassifier(artifactCoords);

        return parsed.artifact()
                     .async()
                     .flatMap(artifact -> resolveArtifactBytes(artifact,
                                                               parsed.classifier()))
                     .flatMap(jarBytes -> BlueprintArtifactParser.parse(jarBytes)
                                                                 .mapError(BlueprintRejected.FACTORY)
                                                                 .async())
                     .flatMap(artifact -> expandAndStoreArtifact(artifact,
                                                                 parsed.baseCoords(),
                                                                 registerOnly,
                                                                 force))
                     .onFailure(cause -> log.warn("Failed to publish blueprint from artifact (registerOnly={}): {}",
                                                  registerOnly,
                                                  cause.message()));
    }

    private Promise<byte[]> resolveArtifactBytes(Artifact artifact, String classifier) {
        return Repository.orElseWhenAbsent(repository.locate(artifact, classifier)
                                                     .flatMap(BlueprintServiceInstance::readLocationBytes),
                                           () -> resolveFromArtifactStore(artifact));
    }

    private record ParsedArtifactCoords(Result<Artifact> artifact, String classifier, String baseCoords) {
        static ParsedArtifactCoords parsedArtifactCoords(Result<Artifact> artifact,
                                                         String classifier,
                                                         String baseCoords) {
            return new ParsedArtifactCoords(artifact, classifier, baseCoords);
        }
    }

    private static final Cause MISSING_CLASSIFIER = Causes.cause("Invalid artifact coordinates: expected groupId:artifactId:version:classifier (e.g., org.example:my-app:1.0.0:blueprint)");

    private static ParsedArtifactCoords parseArtifactWithClassifier(String coords) {
        var parts = coords.split(":");

        if (parts.length == 4) {
            var baseCoords = parts[0] + ":" + parts[1] + ":" + parts[2];

            return ParsedArtifactCoords.parsedArtifactCoords(Artifact.artifact(baseCoords), parts[3], baseCoords);
        }

        if (parts.length == 3) {
            return ParsedArtifactCoords.parsedArtifactCoords(Artifact.artifact(coords), "blueprint", coords);
        }

        return ParsedArtifactCoords.parsedArtifactCoords(MISSING_CLASSIFIER.result(), "", coords);
    }

    private Promise<byte[]> resolveFromArtifactStore(Artifact artifact) {
        return artifactStore.async(ARTIFACT_STORE_NOT_CONFIGURED)
                            .flatMap(store -> store.resolve(artifact));
    }

    @SuppressWarnings("JBCT-EX-01")
    private static Promise<byte[]> readLocationBytes(Location location) {
        return Promise.lift(Causes::fromThrowable, () -> readStreamBytes(location));
    }

    @SuppressWarnings("JBCT-EX-01")
    private static byte[] readStreamBytes(Location location) throws Exception {
        try (var stream = location.url().openStream()) {
            return stream.readAllBytes();
        }
    }

    @Override
    public Option<ExpandedBlueprint> get(BlueprintId id) {
        return store.get(AetherKey.AppBlueprintKey.appBlueprintKey(id))
                    .flatMap(this::extractBlueprint);
    }

    @Override
    public Option<AetherValue.DeploymentOutcomeValue> outcome(BlueprintId id) {
        return store.get(AetherKey.DeploymentOutcomeKey.deploymentOutcomeKey(id))
                    .filter(AetherValue.DeploymentOutcomeValue.class::isInstance)
                    .map(AetherValue.DeploymentOutcomeValue.class::cast);
    }

    @Override
    public Option<AetherValue.DeploymentOutcomeValue> attributedOutcome(BlueprintId id) {
        var committedAttempt = committedAttempt(id);

        return outcome(id).filter(outcome -> committedAttempt.map(outcome::describesAttempt)
                                                             .or(true));
    }

    private Option<String> committedAttempt(BlueprintId id) {
        return store.get(AetherKey.AppBlueprintKey.appBlueprintKey(id))
                    .filter(AppBlueprintValue.class::isInstance)
                    .map(AppBlueprintValue.class::cast)
                    .map(AppBlueprintValue::attemptId);
    }

    @Override
    public List<ExpandedBlueprint> list() {
        var result = new ArrayList<ExpandedBlueprint>();

        store.forEach(AetherKey.AppBlueprintKey.class,
                      AetherValue.AppBlueprintValue.class,
                      (_, value) -> result.add(value.blueprint()));

        return result;
    }

    /// #963 × #956 — the apply-start record, carrying the SUCCESSOR fence version.
    ///
    /// `DeploymentOutcomeValue` became [VersionFenced] in #805 item 2 while #963 was in flight, and
    /// the applier rejects any write whose version is not the immediate successor of the committed
    /// one. The two publish paths write this record over a **possibly-committed** value — replacing a
    /// stale terminal is precisely why the write exists — so the first-write form
    /// (`inProgress(startedAtMs)`, carrying `FIRST_VERSION`) is wrong here: against an existing
    /// record the applier would drop it silently and the stale terminal would survive, defeating
    /// both #818 and #963's presence-gate, which would then read the PREVIOUS attempt's status.
    ///
    /// Mirrors `ClusterDeploymentState.Active.nextOutcomeVersion`, which is the same derivation for
    /// the FSM's own write sites.
    ///
    /// **This is a read-then-write, the lost-update shape #956 fences, so it is paired with the same
    /// bounded confirm-and-retry — see [#confirmOutcomeStart].**
    ///
    /// An earlier version of this argued no retry was needed, because every racing writer produces
    /// an identical value (IN_PROGRESS, empty `failingSlices`, empty cause) differing only in
    /// `startedAtMs`, so losing one loses nothing. **That premise covers publish racing publish and
    /// does not reach publish racing a TERMINAL write.** Nothing orders the two: terminals are
    /// written from four sites in `ClusterDeploymentState.Active`, driven asynchronously by KV
    /// notifications, while a publish is admitted by the Management API with no in-flight gate. A
    /// redeploy of id X issued while the previous apply of X is still settling therefore races its
    /// completion — and those two writers do NOT produce the same value. If the terminal wins, the
    /// publish's IN_PROGRESS is dropped, the previous attempt's terminal survives, and
    /// `applyNotYetTerminal` reads it as the state of the NEW apply. That is #818 broken and #963's
    /// gate reading the wrong attempt.
    /// Retry budget for the fenced apply-start write, mirroring
    /// `ClusterDeploymentState.Active.MAX_OUTCOME_MERGE_ATTEMPTS`. Each attempt re-reads committed
    /// state, so this bounds CONTENTION, not transport failure.
    int MAX_OUTCOME_START_ATTEMPTS = 5;

    private AetherValue.DeploymentOutcomeValue startedOutcome(BlueprintId id, String attemptId) {
        return startedOutcome(outcome(id), attemptId);
    }

    private static AetherValue.DeploymentOutcomeValue startedOutcome(Option<AetherValue.DeploymentOutcomeValue> committed,
                                                                     String attemptId) {
        var successor = committed.map(AetherValue.DeploymentOutcomeValue::outcomeVersion)
                                 .map(version -> version + 1)
                                 .or(AetherValue.DeploymentOutcomeValue.FIRST_VERSION);

        return AetherValue.DeploymentOutcomeValue.inProgress(System.currentTimeMillis(), successor, attemptId);
    }

    /// #972 — the id of one publish attempt, stamped into its `AppBlueprintValue` and its apply-start
    /// record. Random rather than derived from committed state: two publishes of one id must never share
    /// an attempt, and nothing committed is available to derive one from before the publish batch lands.
    private static String newAttemptId() {
        return UUID.randomUUID().toString();
    }

    /// The confirmation step [VersionFenced] prescribes, and the reason the publish path is safe
    /// against a racing terminal write.
    ///
    /// A fenced rejection mutates nothing, emits no notification and does NOT fail the batch it rode
    /// in — `KVStore.handlePut` returns the committed value untouched — so `cluster.apply`
    /// succeeding says nothing about whether the apply-start record landed. The only way to know is
    /// to re-read committed state after the apply resolves.
    ///
    /// "Landed" is `status == IN_PROGRESS`, not "the value I wrote". A competing PUBLISH writes an
    /// identical record, so its win is as good as ours and needs no retry; a competing TERMINAL
    /// leaves SUCCEEDED/FAILED/ROLLED_BACK, which is the case that must retry — and it retries with
    /// a freshly derived successor, so it makes progress against a moving committed version.
    ///
    /// Bounded, for the same reason #956 bounds its merge: each attempt is a fresh read, so progress
    /// needs only that some attempt find no competing writer, and a budget stops a pathological
    /// contender turning a publish into an unbounded resubmission loop.
    ///
    /// #972: exhaustion no longer fails the publish. The record left behind is a terminal for an EARLIER
    /// attempt, and since every terminal carries the attempt it closes, that terminal no longer
    /// attributes to this apply: the FSM's gate reads this apply as not yet terminal, so its own
    /// completion or failure still writes its own terminal, and the status route does not report the
    /// earlier attempt's outcome against the live blueprint. Failing the caller here would tell it the
    /// opposite of what the cluster does.
    ///
    /// #4334: an attempt refused as older than a newer write is decided again from the committed values, not from the local store, which can
    /// be behind them. When every submission of it is refused, that is exhaustion too, and it ends the same way.
    private Promise<ExpandedBlueprint> confirmOutcomeStart(ExpandedBlueprint expanded, String attemptId, int attempt) {
        if (attemptState(expanded.id()).outcomeStartSettled(attemptId)) {
            return Promise.success(expanded);
        }

        if (attempt >= MAX_OUTCOME_START_ATTEMPTS) {
            return outcomeStartGivenUp(expanded, attempt, "fenced out by terminal writes for a previous apply");
        }

        log.debug("Apply-start record for blueprint {} was fenced out (attempt {}), retrying against the"
                 + " current committed value",
                  expanded.id().asString(),
                  attempt);

        return attemptWrite(expanded.id(),
                            held -> outcomeStartOver(expanded.id(),
                                                     attemptId,
                                                     held)).submit(outcomeStartWrite(expanded.id(),
                                                                                     attemptId,
                                                                                     outcome(expanded.id())))
                           .fold(result -> result.fold(cause -> outcomeStartRefused(expanded, attempt + 1, cause),
                                                       confirmation -> afterOutcomeStart(expanded,
                                                                                         attemptId,
                                                                                         attempt + 1,
                                                                                         confirmation)));
    }

    private Promise<ExpandedBlueprint> afterOutcomeStart(ExpandedBlueprint expanded,
                                                         String attemptId,
                                                         int attempt,
                                                         Confirmation confirmation) {
        return confirmation == Confirmation.SETTLED
               ? Promise.success(expanded)
               : confirmOutcomeStart(expanded, attemptId, attempt);
    }

    /// FER: only the exhausted refusals are absorbed, for the reason #972 gives on [#confirmOutcomeStart]: the apply still records its own
    /// outcome. Every other failure is the caller's.
    private static Promise<ExpandedBlueprint> outcomeStartRefused(ExpandedBlueprint expanded,
                                                                  int attempt,
                                                                  Cause cause) {
        return cause instanceof EnsureWrite.NotSettled
               ? outcomeStartGivenUp(expanded,
                                     attempt,
                                     "not settled: every submission of it was refused as older than a newer write")
               : cause.promise();
    }

    private static Promise<ExpandedBlueprint> outcomeStartGivenUp(ExpandedBlueprint expanded,
                                                                  int attempt,
                                                                  String reason) {
        log.warn("Blueprint {} is published; after {} attempts its apply-start record was {}. A terminal"
                + " record still in place belongs to an earlier attempt, so this apply is still treated as in"
                + " progress and records its own outcome when it settles.",
                 expanded.id().asString(),
                 attempt,
                 reason);

        return Promise.success(expanded);
    }

    private static Decision<AetherKey, Confirmation> outcomeStartOver(BlueprintId id,
                                                                      String attemptId,
                                                                      AttemptState held) {
        return held.outcomeStartSettled(attemptId)
               ? new Decision.Done<>(Confirmation.SETTLED)
               : outcomeStartWrite(id, attemptId, held.outcome());
    }

    private static Decision.Write<AetherKey, Confirmation> outcomeStartWrite(BlueprintId id,
                                                                             String attemptId,
                                                                             Option<AetherValue.DeploymentOutcomeValue> committed) {
        return confirmationWrite(new Put<>(DeploymentOutcomeKey.deploymentOutcomeKey(id),
                                           startedOutcome(committed, attemptId)));
    }

    private static Decision.Write<AetherKey, Confirmation> confirmationWrite(KVCommand<AetherKey> put) {
        return new Decision.Write<>(List.of(put), _ -> Confirmation.WRITTEN);
    }

    private DecidedWrite<AetherKey, AetherValue, Confirmation> attemptWrite(BlueprintId id,
                                                                            Fn1<Decision<AetherKey, Confirmation>, AttemptState> decide) {
        return DecidedWrite.<AetherKey, AetherValue, Confirmation> decidedWrite(cluster::apply,
                                                                                attemptKeys(id),
                                                                                AetherValue.class,
                                                                                held -> decide.apply(AttemptState.attemptState(held)));
    }

    /// The order [AttemptState#attemptState] reads the values in.
    private static List<AetherKey> attemptKeys(BlueprintId id) {
        return List.of(DeploymentOutcomeKey.deploymentOutcomeKey(id),
                       AetherKey.DeploymentApplyKey.deploymentApplyKey(id),
                       AetherKey.AppBlueprintKey.appBlueprintKey(id));
    }

    private AttemptState attemptState(BlueprintId id) {
        return AttemptState.attemptState(attemptKeys(id).stream().map(store::get).toList());
    }

    /// What a confirmation write ended with: the read after a refusal showed nothing is left to write, or the write was applied, which does not
    /// say that it landed (a fence can still have dropped it).
    private enum Confirmation {
        SETTLED,
        WRITTEN
    }

    /// What is committed about the publish attempts of one blueprint id, from the local store or from a read through the cluster.
    private record AttemptState(Option<AetherValue.DeploymentOutcomeValue> outcome,
                                Option<AetherValue.DeploymentApplyValue> apply,
                                Option<AppBlueprintValue> blueprint) {
        static AttemptState attemptState(List<Option<AetherValue>> held) {
            return new AttemptState(typed(held.get(0), AetherValue.DeploymentOutcomeValue.class),
                                    typed(held.get(1), AetherValue.DeploymentApplyValue.class),
                                    typed(held.get(2), AppBlueprintValue.class));
        }

        private static <T> Option<T> typed(Option<AetherValue> held, Class<T> type) {
            return held.filter(type::isInstance)
                       .map(type::cast);
        }

        /// #1974 — no apply-start write may regress a terminal, so the retry stops on any of:
        ///   - an IN_PROGRESS record (ours, or a competing publish's identical one);
        ///   - a record that describes THIS attempt: the apply this publish started has already settled, and
        ///     replacing its SUCCEEDED/FAILED/ROLLED_BACK with IN_PROGRESS would erase the real outcome
        ///     (the retry used to do exactly that when the apply finished before the confirmation read);
        ///   - a committed blueprint of ANOTHER attempt: a newer publish owns the id and its record is not ours
        ///     to replace.
        /// Only a terminal of an EARLIER attempt, beside this attempt's own blueprint, is retried over.
        boolean outcomeStartSettled(String attemptId) {
            var inProgressOrOwn = outcome.filter(value -> value.status() == AetherValue.DeploymentOutcomeStatus.IN_PROGRESS || value.describesAttempt(attemptId))
                                         .isPresent();

            return inProgressOrOwn || superseded(attemptId);
        }

        /// The apply record landed, or this attempt's apply already closed (its terminal outcome is committed), or a newer publish owns the id. In
        /// the last two the record must not be written again: it would reopen a closed apply, or open one for an attempt that lost the id.
        boolean applyRecordSettled(String attemptId) {
            var landed = apply.filter(record -> record.attemptId()
                                                      .equals(attemptId)).isPresent();
            var closed = outcome.filter(value -> value.status() != AetherValue.DeploymentOutcomeStatus.IN_PROGRESS && value.describesAttempt(attemptId))
                                .isPresent();

            return landed || closed || superseded(attemptId);
        }

        private boolean superseded(String attemptId) {
            return blueprint.map(AppBlueprintValue::attemptId)
                            .filter(committed -> !committed.equals(attemptId))
                            .isPresent();
        }
    }

    @Override
    public Promise<Unit> delete(BlueprintId id) {
        return removeFromStore(AetherKey.AppBlueprintKey.appBlueprintKey(id)).onFailure(cause -> log.warn("Failed to delete blueprint {}: {}",
                                                                                                          id.asString(),
                                                                                                          cause.message()));
    }

    @Override
    public Result<Blueprint> validate(String dsl) {
        return BlueprintParser.parse(dsl);
    }

    @Override
    public Promise<Blueprint> validateDeployable(String dsl) {
        return validate(dsl).async()
                       .flatMap(this::preflightWithoutStoring);
    }

    /// #3273: the dry run derives the slice stream bindings through [#sliceStreamBindings], the one function [#storeBlueprint]
    /// derives them with, so the `resources.toml` gates (STRONG consistency, reserved or system source kinds, inert stream and
    /// consumer keys) refuse here exactly what they refuse at publish. The derived bindings are discarded: nothing is stored.
    private Promise<Blueprint> preflightWithoutStoring(Blueprint blueprint) {
        return BlueprintExpander.expand(blueprint, repository)
                                .flatMap(this::validatePubSub)
                                .flatMap(preflighted -> sliceStreamBindings(preflighted.expanded()))
                                .map(_ -> blueprint);
    }

    private Promise<PublishedBlueprint> expandAndStoreArtifact(BlueprintArtifact blueprintArtifact,
                                                               String artifactCoords,
                                                               boolean registerOnly,
                                                               boolean force) {
        return BlueprintExpander.expand(blueprintArtifact.blueprint(),
                                        repository)
                                .flatMap(expanded -> applyResourcesConfig(expanded,
                                                                          blueprintArtifact.resourcesConfig()))
                                .flatMap(this::validatePubSub)
                                .flatMap(preflighted -> storeAllInSingleBatch(preflighted,
                                                                              blueprintArtifact.resourcesConfig(),
                                                                              blueprintArtifact.roleHints(),
                                                                              blueprintArtifact.schemaMigrations(),
                                                                              artifactCoords,
                                                                              registerOnly,
                                                                              force))
                                .onSuccess(this::raiseDeployWarnings);
    }

    /// #1336: the stream bindings are derived BEFORE any command is built, so a gating stream rule
    /// refuses the publish with its named cause and nothing is applied; the rejected declarations
    /// ride out on the answer.
    private Promise<PublishedBlueprint> storeAllInSingleBatch(Preflighted preflighted,
                                                              Option<String> resourcesConfig,
                                                              Map<String, String> roleHints,
                                                              Map<String, List<MigrationEntry>> migrations,
                                                              String artifactCoords,
                                                              boolean registerOnly,
                                                              boolean force) {
        var expanded = preflighted.expanded();

        return ensureMigrationOwnership(expanded.id(),
                                        migrations).flatMap(_ -> ensureNoUndoneReapplied(migrations, force))
                                       .flatMap(_ -> StreamResourceValidator.ensureHonourableConsistency(resourcesConfig))
                                       .flatMap(_ -> replicationContext())
                                       .flatMap(replication -> streamBindings(expanded.id(),
                                                                              resourcesConfig,
                                                                              roleHints,
                                                                              replication,
                                                                              this::committedStreamConfig))
                                       .map(bindings -> bindings.withWarnings(preflighted.replicationWarnings()))
                                       .map(bindings -> bindings.withWarnings(deploymentTableWarnings(resourcesConfig)))
                                       .async()
                                       .flatMap(bindings -> applyAllCommands(expanded,
                                                                             preflighted.declaredRoutes(),
                                                                             bindings,
                                                                             migrations,
                                                                             artifactCoords,
                                                                             registerOnly));
    }

    private Promise<PublishedBlueprint> applyAllCommands(ExpandedBlueprint expanded,
                                                         Map<Artifact, List<DeclaredRoute>> declaredRoutes,
                                                         StreamBindings bindings,
                                                         Map<String, List<MigrationEntry>> migrations,
                                                         String artifactCoords,
                                                         boolean registerOnly) {
        var attemptId = newAttemptId();
        var record = applyRecord(expanded, attemptId);
        var commands = buildAllCommands(expanded,
                                        declaredRoutes,
                                        streamBindingsPut(expanded.id(), bindings.bound()),
                                        migrations,
                                        artifactCoords,
                                        registerOnly,
                                        attemptId,
                                        record);

        return cluster.apply(commands)
                      .flatMap(_ -> confirmOutcomeStart(expanded, attemptId, 0))
                      .flatMap(stored -> confirmApplyRecord(stored, attemptId, record, 0))
                      .map(stored -> PublishedBlueprint.publishedBlueprint(stored,
                                                                           bindings.rejected(),
                                                                           bindings.warnings()));
    }

    // -- the apply record (phase-3 design 8.3 B17, spec Q8, R-4.1.1..R-4.1.3, NT-86, NT-118) -----------------------------
    /// The failure of a publish whose apply record never landed: with no open apply the cluster FSM never writes SUCCEEDED, so the deployment
    /// would sit IN_PROGRESS for good. Reported to the publisher instead of confirming a publish that cannot complete.
    /// `source` is the refusal that ended the retries, none when the fence dropped each of them.
    @SuppressWarnings("JBCT-CAUSE-04")
    private record ApplyRecordNotConfirmed(String blueprintId, Option<Cause> source, String message) implements Cause {
        static final Fn2<ApplyRecordNotConfirmed, String, Option<Cause>> FACTORY = Causes.forTwoValues("Blueprint %s is published but its apply record did not land; it would never complete",
                                                                                                       ApplyRecordNotConfirmed::new);

        static ApplyRecordNotConfirmed applyRecordNotConfirmed(BlueprintId id, Option<Cause> source) {
            return FACTORY.apply(id.asString(), source);
        }
    }

    private Option<KVCommand<AetherKey>> applyRecord(ExpandedBlueprint expanded, String attemptId) {
        return recordsApply
               ? Option.some(applyRecordPut(expanded, attemptId))
               : Option.none();
    }

    private KVCommand<AetherKey> applyRecordPut(ExpandedBlueprint expanded, String attemptId) {
        return new Put<>(AetherKey.DeploymentApplyKey.deploymentApplyKey(expanded.id()),
                         new AetherValue.DeploymentApplyValue(attemptId,
                                                              previousBlueprint(expanded),
                                                              System.currentTimeMillis()));
    }

    /// R-4.1.2: what a rollback restores: the same-id overwritten value; otherwise the blueprint of the committed target's prior version;
    /// otherwise none (delete).
    private Option<AppBlueprintValue> previousBlueprint(ExpandedBlueprint expanded) {
        return committedBlueprint(expanded.id()).orElse(() -> priorActiveBlueprint(expanded));
    }

    private Option<AppBlueprintValue> committedBlueprint(BlueprintId id) {
        return store.get(AetherKey.AppBlueprintKey.appBlueprintKey(id))
                    .filter(AppBlueprintValue.class::isInstance)
                    .map(AppBlueprintValue.class::cast);
    }

    private Option<AppBlueprintValue> priorActiveBlueprint(ExpandedBlueprint expanded) {
        return Option.from(expanded.loadOrder().stream().findFirst())
                     .map(slice -> slice.artifact()
                                        .base())
                     .flatMap(base -> store.get(AetherKey.SliceTargetKey.sliceTargetKey(base)))
                     .filter(AetherValue.SliceTargetValue.class::isInstance)
                     .map(AetherValue.SliceTargetValue.class::cast)
                     .map(AetherValue.SliceTargetValue::currentVersion)
                     .flatMap(prior -> committedBlueprint(BlueprintId.blueprintId(expanded.id()
                                                                                          .base()
                                                                                          .withVersion(prior))));
    }

    /// The existing re-read, extended to the apply record: it landed (this attempt's record is committed), or it already did its job (the apply
    /// closed: this attempt's terminal outcome is committed), or a newer publish owns the id. Anything else is retried, bounded, then reported.
    /// A retry re-applies the record the publish batch carried: `previous` is what the publish overwrote, and re-deriving it now would read the
    /// blueprint this publish just committed.
    private Promise<ExpandedBlueprint> confirmApplyRecord(ExpandedBlueprint expanded,
                                                          String attemptId,
                                                          Option<KVCommand<AetherKey>> record,
                                                          int attempt) {
        if (record.isEmpty() || attemptState(expanded.id()).applyRecordSettled(attemptId)) {
            return Promise.success(expanded);
        }

        if (attempt >= MAX_OUTCOME_START_ATTEMPTS) {
            return ApplyRecordNotConfirmed.applyRecordNotConfirmed(expanded.id(),
                                                                   Option.none())
                                          .promise();
        }

        return record.map(put -> repeatApplyRecord(expanded, attemptId, put, attempt + 1))
                     .or(Promise.success(expanded));
    }

    /// #4334: a repeat refused as older than a newer write is decided again from the committed values. It is always the SAME put.
    private Promise<ExpandedBlueprint> repeatApplyRecord(ExpandedBlueprint expanded,
                                                         String attemptId,
                                                         KVCommand<AetherKey> put,
                                                         int attempt) {
        return attemptWrite(expanded.id(),
                            held -> applyRecordOver(attemptId, put, held)).submit(confirmationWrite(put))
                           .mapError(cause -> applyRecordFailure(expanded.id(),
                                                                 cause))
                           .flatMap(confirmation -> afterApplyRecord(expanded, attemptId, put, attempt, confirmation));
    }

    private static Decision<AetherKey, Confirmation> applyRecordOver(String attemptId,
                                                                     KVCommand<AetherKey> put,
                                                                     AttemptState held) {
        return held.applyRecordSettled(attemptId)
               ? new Decision.Done<>(Confirmation.SETTLED)
               : confirmationWrite(put);
    }

    private Promise<ExpandedBlueprint> afterApplyRecord(ExpandedBlueprint expanded,
                                                        String attemptId,
                                                        KVCommand<AetherKey> put,
                                                        int attempt,
                                                        Confirmation confirmation) {
        return confirmation == Confirmation.SETTLED
               ? Promise.success(expanded)
               : confirmApplyRecord(expanded, attemptId, Option.some(put), attempt);
    }

    private static Cause applyRecordFailure(BlueprintId id, Cause cause) {
        return cause instanceof EnsureWrite.NotSettled
               ? ApplyRecordNotConfirmed.applyRecordNotConfirmed(id, Option.some(cause))
               : cause;
    }

    /// Deploy-time single-migrator gate. Every datasource this artifact declares migrations for must
    /// be unclaimed or already claimed by this same blueprint; otherwise the whole publish is
    /// rejected before a single command is applied, so a second migrator never lands in KV.
    /// A blueprint declaring no migrations passes trivially — sharing a datasource for reads and
    /// writes is legal, only duplicate migration ownership is refused.
    ///
    /// Ownership is compared on the blueprint's `ArtifactBase` (group:artifact, version stripped),
    /// matching `ClusterDeploymentState.hasConflictingOwnership`: republishing `my-app:1.0.1` over
    /// records written by `my-app:1.0.0` is the same owner advancing its own schema, not a conflict.
    ///
    /// `firstFailureOf`, not `allOf`: accumulation would fold the conflicts into a composite cause,
    /// and a composite is not `HttpStatusAware` — the publish endpoint would answer 500 instead of
    /// the 409 the typed cause declares. The first conflict is also the whole answer, since the
    /// publish is refused outright either way.
    private Result<Unit> ensureMigrationOwnership(BlueprintId owner, Map<String, List<MigrationEntry>> migrations) {
        return Result.firstFailureOf(migrations.keySet()
                                               .stream()
                                               .map(datasource -> ensureDatasourceUnclaimed(owner, datasource))
                                               .toList()).mapToUnit();
    }

    private Result<Unit> ensureDatasourceUnclaimed(BlueprintId owner, String datasource) {
        return currentMigrationOwner(datasource).filter(current -> !current.base()
                                                                           .equals(owner.base()))
                                    .map(current -> ownershipConflict(datasource, current, owner))
                                    .or(Result::unitResult);
    }

    private static Result<Unit> ownershipConflict(String datasource, BlueprintId current, BlueprintId rejected) {
        return SchemaError.DatasourceOwnershipConflict.datasourceOwnershipConflict(datasource, current, rejected).result();
    }

    /// #834: the declared version wins on every publish, but a record an operator left by undo or baseline holds a lower version
    /// ON PURPOSE, and a publish declaring a higher one makes `migrate()` re-apply every version the history table no longer
    /// holds. Refused before any command is applied, naming the versions that would come back, unless `force`. First failure only,
    /// for the same reason as [#ensureMigrationOwnership]: a composite cause is not `HttpStatusAware`.
    private Result<Unit> ensureNoUndoneReapplied(Map<String, List<MigrationEntry>> migrations, boolean force) {
        return force
               ? Result.unitResult()
               : Result.firstFailureOf(migrations.entrySet()
                                                 .stream()
                                                 .map(entry -> ensureDatasourceNotReapplied(entry.getKey(),
                                                                                            declaredVersions(entry.getValue())))
                                                 .toList()).mapToUnit();
    }

    private Result<Unit> ensureDatasourceNotReapplied(String datasource, List<Integer> declared) {
        return interventionRecord(datasource).flatMap(record -> reapplication(record, declared))
                                 .map(BlueprintServiceInstance::refused)
                                 .or(Result::unitResult);
    }

    private static Result<Unit> refused(Cause cause) {
        return cause.result();
    }

    private Option<SchemaVersionValue> interventionRecord(String datasource) {
        return store.get(SchemaVersionKey.schemaVersionKey(datasource))
                    .filter(SchemaVersionValue.class::isInstance)
                    .map(SchemaVersionValue.class::cast)
                    .filter(record -> record.reachedBy()
                                            .guardsRepublish());
    }

    private static Option<Cause> reapplication(SchemaVersionValue record, List<Integer> declared) {
        var reapplied = declared.stream().filter(version -> version > record.currentVersion()).toList();

        return Option.option(reapplied)
                     .filter(versions -> !versions.isEmpty())
                     .map(versions -> SchemaError.RepublishWouldReapply.republishWouldReapply(record.datasourceName(),
                                                                                              record.reachedBy(),
                                                                                              record.currentVersion(),
                                                                                              versions));
    }

    private Option<BlueprintId> currentMigrationOwner(String datasource) {
        return store.get(SchemaVersionKey.schemaVersionKey(datasource))
                    .filter(SchemaVersionValue.class::isInstance)
                    .map(SchemaVersionValue.class::cast)
                    .map(SchemaVersionValue::owningBlueprint);
    }

    private List<KVCommand<AetherKey>> buildAllCommands(ExpandedBlueprint expanded,
                                                        Map<Artifact, List<DeclaredRoute>> declaredRoutes,
                                                        KVCommand<AetherKey> streamBindings,
                                                        Map<String, List<MigrationEntry>> migrations,
                                                        String artifactCoords,
                                                        boolean registerOnly,
                                                        String attemptId,
                                                        Option<KVCommand<AetherKey>> record) {
        var commands = new ArrayList<KVCommand<AetherKey>>();

        commands.add(buildBlueprintPutCommand(expanded, registerOnly, attemptId, declaredRoutes));
        // #759 review, BLOCKING: a fresh publish reuses `expanded.id()` on a retry after a prior
        // FAILED/ROLLED_BACK attempt of the SAME blueprint id, and `outcome(id)` otherwise keeps
        // returning that stale terminal record — indistinguishable from the new attempt already
        // having failed — until the new attempt itself reaches a terminal transition. Bundling this
        // Remove into the SAME consensus batch as the AppBlueprintKey Put above makes the two land
        // atomically, so at any instant `id` is either in flight with no outcome, or terminal with
        // exactly one, never "in flight" while `outcome(id)` still shows the LAST attempt's result.
        // `DeploymentOutcomeValue` is not fenced (no `EpochBearing`/`LeaderValue`), so the witnessless
        // `Remove(key)` constructor is admitted unconditionally by the applier. No FSM event is wired
        // for `DeploymentOutcomeKey` changes (unlike `AppBlueprintKey`'s `handleAppBlueprintChange`/
        // `handleAppBlueprintRemoval`), so this Remove's position in the batch relative to the Put
        // above is NOT load-bearing — nothing subscribes to either notification.
        // #963: was a bare Remove. A Put of IN_PROGRESS clears the stale terminal exactly as the
        // Remove did AND records that THIS attempt started, so "no terminal yet" is a positive fact
        // rather than an absence. Absence was what five rounds of #924 condemned deployments on.
        commands.add(new Put<>(DeploymentOutcomeKey.deploymentOutcomeKey(expanded.id()),
                               startedOutcome(expanded.id(), attemptId)));
        // Q8 (FSM2 only): the open apply, and what a rollback restores, ride the same batch.
        record.onPresent(commands::add);
        // Slice META-INF/resources.toml is intentionally NOT published to KV — it is local to
        // each node and applied via the per-slice intrinsic config layer at slice load
        // (see SliceStore.loadSlice). The resourcesConfig parameter is kept here because the
        // ExpandedBlueprint already embeds it for downstream consumers (e.g., schema gating).
        //
        // Stage-3 (stream-namespaces §8.5): the per-blueprint alias→ResourceAddress bindings ARE
        // published to KV (replicated), so the per-slice runtime FSM can resolve refcount targets.
        // #1336: the bindings were derived from the embedded resources.toml + roleHints by
        // `streamBindings` before this batch was built. A section failing a per-alias rule is left
        // out of the entry and reported on the answer; a rule leaving nothing to bind has already
        // refused the publish, so no batch reaches here for it. #1262's STRONG refusal
        // (StreamResourceValidator.ensureHonourableConsistency in storeAllInSingleBatch) runs before
        // that derivation — registerOnly included: a STRONG blueprint is not even registered.
        commands.add(streamBindings);
        if (!migrations.isEmpty()) {
            commands.addAll(buildSchemaMigrationCommands(migrations, artifactCoords, expanded.id()));
        }

        return commands;
    }

    /// #1336 — one derivation's answer: the aliases that bind and the declarations that did not, by
    /// field and rule.
    private record StreamBindings(List<NamedAddress> bound,
                                  List<StreamValidationFailure> rejected,
                                  List<StreamValidationWarning> warnings) {
        static StreamBindings streamBindings(List<NamedAddress> bound,
                                             List<StreamValidationFailure> rejected,
                                             List<StreamValidationWarning> warnings) {
            return new StreamBindings(bound, rejected, warnings);
        }

        /// These bindings with `more` warnings appended (#1564: the slice-jar replication preflight's).
        StreamBindings withWarnings(List<StreamValidationWarning> more) {
            return new StreamBindings(bound,
                                      rejected,
                                      Stream.concat(warnings.stream(), more.stream()).toList());
        }
    }

    /// #1564: the slice-jar pre-flights passed, with the replication warnings they raised — carried to the
    /// publish answer, since the blueprint record itself must not hold deploy-response data.
    /// #3389: `declaredRoutes` are the routes the slice jars' topologies declare per artifact; they ride the blueprint Put so the leader
    /// declares them in the route table before any slice loads.
    private record Preflighted(ExpandedBlueprint expanded,
                               List<StreamValidationWarning> replicationWarnings,
                               Map<Artifact, List<DeclaredRoute>> declaredRoutes) {}

    /// #1564: the committed cluster config read as replication state — the `[replication]` defaults and the
    /// desired core count — the same conversion the nodes resolve resource declarations with at activation.
    private Option<StreamConfig> committedStreamConfig(String engineKey) {
        return store.getTyped(AetherKey.StreamConfigKey.streamConfigKey(engineKey),
                              StreamConfigValue.class)
                    .map(StreamConfigValue::config);
    }

    private Result<ReplicationContext> replicationContext() {
        return ClusterReplication.context(store.getTyped(AetherKey.ClusterConfigKey.CURRENT, ClusterConfigValue.class));
    }

    /// #1564 (owner ruling, know 596bdfd07(3)): every deploy warning is LOUD — the deploy response carries it,
    /// and it is raised as a `deploy-warning` operator warning (#1617, R10): a WARN log plus a cluster event.
    @Contract
    /// The LOUD warning (an explicitly declared RF below 3) is the CRITICAL `replication-factor-below-three`, as at
    /// activation (v1735); every other deploy warning is `deploy-warning` (WARNING).
    private static OperatorWarningCode deployWarningCode(String rule) {
        return ReplicationWarning.FACTOR_BELOW_THREE.code().equals(rule)
               ? OperatorWarningCode.REPLICATION_FACTOR_BELOW_THREE
               : OperatorWarningCode.DEPLOY_WARNING;
    }

    private void raiseDeployWarnings(PublishedBlueprint published) {
        var blueprint = published.blueprint().id().asString();

        published.warnings()
                 .forEach(warning -> OperatorWarnings.raise(log,
                                                            operatorWarnings,
                                                            deployWarningCode(warning.rule()),
                                                            blueprint,
                                                            "Blueprint {} deploy warning [{}] at {}: {}",
                                                            blueprint,
                                                            warning.rule(),
                                                            warning.field(),
                                                            warning.message()));
    }

    /// #4397 (#2986 P2-D6): the deployment reads `[deployment]` from blueprint.toml only, so one written in
    /// resources.toml is reported on the publish answer.
    private static List<StreamValidationWarning> deploymentTableWarnings(Option<String> resourcesConfig) {
        return resourcesConfig.filter(BlueprintParser::declaresDeploymentTable)
                              .map(_ -> StreamValidationWarning.streamValidationWarning("resources.toml [deployment]",
                                                                                        "deployment-table-in-resources",
                                                                                        "has no effect here; write [deployment] in blueprint.toml"
                                                                                       + " (jbct-maven-plugin: src/main/blueprint/additions.toml, also for [security.overrides])"))
                              .stream()
                              .toList();
    }

    /// The ONE derivation of a blueprint's alias→address bindings, shared by both publish paths (#1066).
    /// `publishFromArtifact` feeds it the blueprint jar's `resources.toml`; the body publish feeds it each
    /// distinct slice-jar `resources.toml` (see [#sliceStreamBindingsCommand]). Both paths calling one
    /// function is what makes them store the same bindings for the same declaration by construction.
    ///
    /// #1336: this used to fold the validator's all-or-nothing result with `.or(List.of())`, so ONE
    /// invalid section emptied the whole entry and every slice then failed with a generic
    /// `UnboundStreamAlias`. It now partitions: a section failing a per-alias rule is dropped and
    /// returned in `rejected`; a rule leaving nothing to bind is the `Result` failure and refuses the
    /// publish — see [StreamResourceValidator#partition] for which rules are which.
    ///
    /// #3334 (section 2.5): `committedRows` is the committed `StreamConfigKey` row by engine key, so a redeploy that
    /// changes an immutable key of a committed stream is refused here, before any command is built.
    private static Result<StreamBindings> streamBindings(BlueprintId blueprintId,
                                                         Option<String> resourcesConfig,
                                                         Map<String, String> roleHints,
                                                         ReplicationContext replication,
                                                         Function<String, Option<StreamConfig>> committedRows) {
        return StreamResourceValidator.partition(resourcesConfig,
                                                 blueprintId.artifact(),
                                                 roleHints,
                                                 replication,
                                                 committedRows)
                                      .map(partition -> StreamBindings.streamBindings(toNamedAddresses(blueprintId,
                                                                                                       partition.accepted()),
                                                                                      partition.rejected(),
                                                                                      partition.warnings()));
    }

    private static KVCommand<AetherKey> streamBindingsPut(BlueprintId blueprintId, List<NamedAddress> bindings) {
        return new Put<>(BlueprintStreamBindingsKey.blueprintStreamBindingsKey(blueprintId),
                         BlueprintStreamBindingsValue.blueprintStreamBindingsValue(bindings));
    }

    private static List<NamedAddress> toNamedAddresses(BlueprintId blueprintId, Map<String, StreamResource> resources) {
        var namespace = BlueprintNamespace.deriveNamespace(blueprintId).or("");
        var collected = new ArrayList<NamedAddress>();

        resources.forEach((alias, resource) -> resolveBindingEntry(namespace, alias, resource).onPresent(collected::add));

        return List.copyOf(collected);
    }

    private static Option<NamedAddress> resolveBindingEntry(String namespace, String alias, StreamResource resource) {
        return switch (resource) {
            case StreamResource.Owned owned -> resolveOwnedAddress(namespace, alias, owned).map(address -> NamedAddress.namedAddress(alias,
                                                                                                                                     address));
            case StreamResource.External external -> Option.some(NamedAddress.namedAddress(alias, external.target()));
        };
    }

    /// Owned-resource address resolution. The blueprint's derived namespace + the local alias +
    /// the explicit version produce the fully-qualified address. `Latest` version specs have no
    /// concrete address at deploy time — the consumer resolves them at subscribe-time against the
    /// live registry, so they're omitted from the bindings map.
    private static Option<ResourceAddress> resolveOwnedAddress(String namespace,
                                                               String alias,
                                                               StreamResource.Owned owned) {
        return switch (owned.version()) {
            case StreamVersionSpec.Exact exact -> ResourceAddress.resourceAddress(namespace, alias, exact.version()).option();
            case StreamVersionSpec.Latest _ -> Option.none();
        };
    }

    /// C-4395-OWNER am10: later than every publish this node has applied, whatever its clock says, so a publish always sorts after the ones it
    /// could see. Two publishes that have not seen each other are ordered by clock.
    private long nextPublishTime() {
        var published = new ArrayList<Long>();

        store.forEach(AppBlueprintKey.class,
                      AppBlueprintValue.class,
                      (_, value) -> published.add(value.publishedAt()));

        return published.stream()
                        .mapToLong(time -> time + 1)
                        .reduce(System.currentTimeMillis(),
                                Math::max);
    }

    private KVCommand<AetherKey> buildBlueprintPutCommand(ExpandedBlueprint expanded,
                                                          boolean registerOnly,
                                                          String attemptId,
                                                          Map<Artifact, List<DeclaredRoute>> declaredRoutes) {
        return new Put<>(AppBlueprintKey.appBlueprintKey(expanded.id()),
                         AppBlueprintValue.appBlueprintValue(expanded,
                                                             registerOnly,
                                                             attemptId,
                                                             declaredRoutes,
                                                             nextPublishTime()));
    }

    private Promise<ExpandedBlueprint> applyResourcesConfig(ExpandedBlueprint expanded,
                                                            Option<String> resourcesConfig) {
        return Promise.success(resourcesConfig.map(rc -> expanded.withResourcesConfig(Option.some(rc))).or(expanded));
    }

    private List<KVCommand<AetherKey>> buildSchemaMigrationCommands(Map<String, List<MigrationEntry>> migrations,
                                                                    String artifactCoords,
                                                                    BlueprintId owningBlueprint) {
        return migrations.entrySet()
                         .stream()
                         .map(entry -> buildMigrationCommand(entry, artifactCoords, owningBlueprint))
                         .toList();
    }

    private KVCommand<AetherKey> buildMigrationCommand(Map.Entry<String, List<MigrationEntry>> entry,
                                                       String artifactCoords,
                                                       BlueprintId owningBlueprint) {
        var datasource = entry.getKey();
        var migrationList = entry.getValue();
        var maxVersion = declaredVersions(migrationList).stream().mapToInt(Integer::intValue).max().orElse(0);
        var lastFilename = migrationList.isEmpty()
                           ? ""
                           : migrationList.getLast().filename();
        var key = SchemaVersionKey.schemaVersionKey(datasource);
        var value = SchemaVersionValue.schemaVersionValue(datasource,
                                                          maxVersion,
                                                          lastFilename,
                                                          SchemaStatus.PENDING,
                                                          artifactCoords,
                                                          owningBlueprint);

        return new Put<>(key, value);
    }

    private static List<Integer> declaredVersions(List<MigrationEntry> migrationList) {
        return migrationList.stream()
                            .map(MigrationEntry::filename)
                            .filter(f -> f.startsWith("V"))
                            .map(BlueprintService::extractVersionNumber)
                            .sorted()
                            .toList();
    }

    private Promise<Preflighted> validatePubSub(ExpandedBlueprint expanded) {
        return loadAllSliceJars(expanded.loadOrder()).flatMap(sliceJars -> validateSliceJars(expanded, sliceJars));
    }

    private Promise<Preflighted> validateSliceJars(ExpandedBlueprint expanded, List<SliceJar> sliceJars) {
        return storedBlueprintSlices(expanded).flatMap(stored -> validateSliceJars(expanded, sliceJars, stored));
    }

    /// The slices of every OTHER stored blueprint, per blueprint: a route collision between the blueprint being published and
    /// a blueprint stored earlier is only visible when both slice sets are read (#1206), and the refusal names the stored
    /// blueprint. The blueprint's own previous version is excluded (a republish replaces it).
    /// A newer VERSION of a blueprint replaces it, so the two are one blueprint: compared by artifact base (group and artifact
    /// id), as datasource ownership already treats them (#1206).
    private static boolean sameBlueprint(BlueprintId stored, BlueprintId published) {
        return stored.artifact()
                     .base()
                     .equals(published.artifact().base());
    }

    private Promise<List<RoutePrefixCollisionValidator.StoredSlices>> storedBlueprintSlices(ExpandedBlueprint expanded) {
        return Promise.allOf(list().stream()
                                 .filter(other -> !sameBlueprint(other.id(),
                                                                 expanded.id()))
                                 .map(other -> loadAllSliceJars(other.loadOrder()).map(jars -> RoutePrefixCollisionValidator.StoredSlices.storedSlices(other.id()
                                                                                                                                                            .asString(),
                                                                                                                                                       topologiesOf(jars))))
                                 .toList()).map(results -> results.stream()
                                                                  .flatMap(result -> result.option()
                                                                                           .stream())
                                                                  .toList());
    }

    /// #1206: a collision among the blueprint's own slices is a malformed request (400); one with an already-stored blueprint is a
    /// conflict with current state (409).
    private static Cause routeRefusal(Cause cause) {
        return cause instanceof ExpanderError.RoutePrefixConflictsWithStored
               ? BlueprintConflict.FACTORY.apply(cause)
               : BlueprintRejected.FACTORY.apply(cause);
    }

    private Promise<Preflighted> validateSliceJars(ExpandedBlueprint expanded,
                                                   List<SliceJar> sliceJars,
                                                   List<RoutePrefixCollisionValidator.StoredSlices> stored) {
        var topologies = topologiesOf(sliceJars);

        noteConfigSectionPreflightSkipIfBlind(topologies);

        return PubSubValidator.validate(topologies)
                              .flatMap(_ -> TopicTierPreflight.validate(sliceJars, nodeComposite).mapError(BlueprintRejected.FACTORY))
                              .flatMap(_ -> RoutePrefixCollisionValidator.validate(topologies,
                                                                                   stored,
                                                                                   routeVersionInHeader).mapError(BlueprintServiceInstance::routeRefusal))
                              .flatMap(_ -> ConfigSectionPreflightValidator.validate(sliceJars, nodeComposite))
                              .flatMap(_ -> replicationContext())
                              .flatMap(replication -> ReplicationPreflight.validate(sliceJars,
                                                                                    nodeComposite,
                                                                                    replication,
                                                                                    expanded.id().artifact(),
                                                                                    this::committedStreamConfig))
                              .map(warnings -> new Preflighted(expanded,
                                                               warnings,
                                                               declaredRoutesOf(sliceJars)))
                              .async();
    }

    /// #3389: the routes each slice jar declares, by artifact; a jar that declares none has no entry.
    private static Map<Artifact, List<DeclaredRoute>> declaredRoutesOf(List<SliceJar> sliceJars) {
        return sliceJars.stream()
                        .filter(sliceJar -> !routesOf(sliceJar).isEmpty())
                        .collect(Collectors.toUnmodifiableMap(SliceJar::artifact,
                                                              BlueprintServiceInstance::routesOf,
                                                              (first, _) -> first));
    }

    private static List<DeclaredRoute> routesOf(SliceJar sliceJar) {
        return sliceJar.topologies()
                       .stream()
                       .flatMap(topology -> topology.routes()
                                                    .stream())
                       .map(route -> DeclaredRoute.declaredRoute(route.method(),
                                                                 route.path()))
                       .distinct()
                       .toList();
    }

    private static List<SliceTopology> topologiesOf(List<SliceJar> sliceJars) {
        return sliceJars.stream()
                        .flatMap(sliceJar -> sliceJar.topologies()
                                                     .stream())
                        .toList();
    }

    /// Fail-open is a quiet gate by construction (#547): with no [ConfigurationProvider] wired,
    /// [ConfigSectionPreflightValidator] cannot distinguish a present section from an absent one, so
    /// it must not manufacture false positives — but a successful deploy must not read as "checked
    /// and passed" when it was actually "not checked". Same principle as the drain disruption-budget
    /// guard's visible bypass note (`NodeLifecycleRoutes`): a gate that quietly doesn't gate is the
    /// failure mode, so the skip is logged whenever there is at least one resource section it would
    /// otherwise have checked.
    private void noteConfigSectionPreflightSkipIfBlind(List<SliceTopology> topologies) {
        if (nodeComposite.isPresent()) {
            return;
        }

        var resourceCount = topologies.stream().mapToInt(t -> t.resources()
                                                               .size()).sum();

        if (resourceCount > 0) {
            log.warn("Config-section pre-flight (#547) SKIPPED for this deploy: no ConfigurationProvider "
                    + "is wired on this node, so {} declared resource section(s) across {} slice(s) could not "
                    + "be checked against the leader's composite configuration view. Deploy proceeds fail-open — "
                    + "this is 'not checked', not 'checked and passed'.",
                     resourceCount,
                     topologies.size());
        }
    }

    /// FER, kept exactly as the topology-only load this replaces behaved before #1067: a slice whose jar
    /// cannot be located here is left out of both validators instead of failing the publish. Guarantee
    /// earned: none for that slice — it goes unchecked. Mechanism: `Promise.allOf` collects each locate as a
    /// `Result`, and a failed one is dropped by [#locatedSliceJars]. Reachability: `BlueprintExpander.expand`
    /// has already located every slice on the way to `expanded.loadOrder()` and refuses the publish when one
    /// is absent, so this branch is only reachable if the artifact leaves the repository between expansion
    /// and this second locate — a locate-then-evict race, not a normal publish. Since a quiet skip is the
    /// failure mode of any gate (see [#noteConfigSectionPreflightSkipIfBlind]), [#loadSliceJar] logs the drop.
    private Promise<List<SliceJar>> loadAllSliceJars(List<ResolvedSlice> slices) {
        return Promise.allOf(slices.stream().map(this::loadSliceJar).toList()).map(BlueprintServiceInstance::locatedSliceJars);
    }

    private static List<SliceJar> locatedSliceJars(List<Result<SliceJar>> results) {
        return results.stream()
                      .flatMap(result -> result.option()
                                               .stream())
                      .toList();
    }

    private Promise<SliceJar> loadSliceJar(ResolvedSlice slice) {
        return repository.locate(slice.artifact())
                         .map(location -> sliceJar(slice.artifact(),
                                                   location))
                         .onFailure(cause -> log.warn("Pub/sub and config-section pre-flight SKIPPED for slice {}: its jar was "
                                                     + "located at expansion but not now ({}). The publish proceeds with this "
                                                     + "slice unchecked — 'not checked', not 'checked and passed'.",
                                                      slice.artifact().asString(),
                                                      cause.message()));
    }

    /// The jar's own `META-INF/resources.toml`, read by the loader's own function
    /// ([SliceStore#readSliceResourcesToml(URL)]) over this jar alone — the same function the slice loader
    /// reads a slice's intrinsic layer with at load, so the pre-flight and the loader agree on which file is the
    /// slice's (#1067). A jar that cannot be opened reads as shipping no file, and the check then answers from
    /// the node composite alone, which can only refuse more, never admit a section the loader would not see.
    private static SliceJar sliceJar(Artifact artifact, Location location) {
        return SliceJar.sliceJar(artifact,
                                 TopologyParser.parseFromJar(location.url(), artifact.asString()).or(List.of()),
                                 SliceStore.readSliceResourcesToml(location.url()));
    }

    private Promise<PublishedBlueprint> storeBlueprint(Preflighted preflighted) {
        var expanded = preflighted.expanded();

        return sliceStreamBindings(expanded).map(bindings -> bindings.withWarnings(preflighted.replicationWarnings()))
                                  .flatMap(bindings -> storeBlueprintWithKey(AetherKey.AppBlueprintKey.appBlueprintKey(expanded.id()),
                                                                             expanded,
                                                                             preflighted.declaredRoutes(),
                                                                             streamBindingsPut(expanded.id(),
                                                                                               bindings.bound())).map(stored -> PublishedBlueprint.publishedBlueprint(stored,
                                                                                                                                                                      bindings.rejected(),
                                                                                                                                                                      bindings.warnings())));
    }

    /// #1066 — the TOML body publish's stream bindings, derived from its slice jars.
    ///
    /// `publish(String)` serves `POST /api/v1/blueprints`, and therefore `aether blueprint apply` and
    /// Forge's deploy route. It used to write no `BlueprintStreamBindingsKey` at all. Since #1040 made
    /// `BlueprintStreamAddresses` refuse an owning blueprint without bindings, every stream publisher or
    /// stream-access slice deployed this way failed to load and every declarative consumer was never
    /// subscribed. The fix is that the bindings exist; a missing binding stays a loud failure.
    ///
    /// WHERE THE DECLARATIONS COME FROM. A body blueprint is a bare slice list; the `[streams.*]`
    /// declarations live only in each slice jar's `META-INF/resources.toml`. Those jars are resolvable
    /// here by construction — `BlueprintExpander` has already located and read every one of them to build
    /// the load order — so a jar that cannot be read now fails the publish instead of binding a subset.
    ///
    /// WHY THIS EQUALS THE ARTIFACT PATH. The jbct plugin packages one module file,
    /// `src/main/resources/resources.toml`, as both the blueprint jar's and every slice jar's
    /// `META-INF/resources.toml` (`GenerateBlueprintMojo`/`PackageBlueprintMojo` and `PackageSlicesMojo`).
    /// So the distinct slice declarations of a packaged blueprint are exactly the one text
    /// `publishFromArtifact` reads, and [#streamBindings] turns it into the same list. Role hints are
    /// passed EMPTY for the same reason: `publishFromArtifact` aggregates them from `META-INF/slice/`
    /// manifests inside the BLUEPRINT jar, where the plugin never puts any, so that path always derives
    /// with no hints. Taking hints from the slice manifests here would diverge exactly where hints matter
    /// — an unpinned access-only alias would default to `latest` on this path and `1.0.0` on the other —
    /// so hints can only be fixed on both paths together.
    ///
    /// Slices from DIFFERENT modules can ship different texts, a case the artifact path never sees. Their
    /// bindings are unioned, and an alias bound to two different addresses refuses the publish
    /// ([#ensureUnambiguousAliases]): `BlueprintStreamBindingsValue.addressFor` would otherwise answer
    /// with whichever came first and silently misbind the other slice.
    private Promise<StreamBindings> sliceStreamBindings(ExpandedBlueprint expanded) {
        return loadSliceDeclarations(expanded).flatMap(declarations -> replicationContext().flatMap(replication -> sliceBindings(expanded.id(),
                                                                                                                                 declarations,
                                                                                                                                 replication,
                                                                                                                                 this::committedStreamConfig))
                                                                                         .async());
    }

    private Promise<List<Option<String>>> loadSliceDeclarations(ExpandedBlueprint expanded) {
        return Promise.allOf(expanded.loadOrder().stream().map(this::loadSliceResourcesToml).toList()).flatMap(BlueprintServiceInstance::requireAllRead);
    }

    /// Unlike `loadAllTopologies`, which drops an unresolvable jar, a declaration that cannot be read
    /// fails the publish: binding the remaining slices would turn the lost ones into `UnboundStreamAlias`.
    private static Promise<List<Option<String>>> requireAllRead(List<Result<Option<String>>> declarations) {
        return Result.allOf(declarations).async();
    }

    private Promise<Option<String>> loadSliceResourcesToml(ResolvedSlice slice) {
        return repository.locate(slice.artifact())
                         .flatMap(BlueprintServiceInstance::readSliceResourcesToml);
    }

    /// #1262: every slice declaration passes the STRONG-consistency deploy gate before any binding is derived
    /// — the same gate the artifact path runs — so a STRONG stream refuses the publish with its named cause.
    /// #1336: each declaration is then derived on its own; the bound aliases are unioned as before and the
    /// rejections are unioned with them, de-duplicated because slices packaged from one module ship the
    /// same text. A gating failure in any declaration refuses the publish.
    private static Result<StreamBindings> sliceBindings(BlueprintId blueprintId,
                                                        List<Option<String>> declarations,
                                                        ReplicationContext replication,
                                                        Function<String, Option<StreamConfig>> committedRows) {
        return Result.allOf(declarations.stream().map(StreamResourceValidator::ensureHonourableConsistency).toList()).flatMap(_ -> derivedSliceBindings(blueprintId,
                                                                                                                                                        declarations,
                                                                                                                                                        replication,
                                                                                                                                                        committedRows));
    }

    /// A blueprint whose slices ship no `resources.toml` at all still runs the derivation once, with no
    /// document: `partition` owns the blueprint-namespace guard, and skipping it here left the body path
    /// silent about a reserved namespace the artifact path reports (#1336 review, NIT-5).
    private static Result<StreamBindings> derivedSliceBindings(BlueprintId blueprintId,
                                                               List<Option<String>> declarations,
                                                               ReplicationContext replication,
                                                               Function<String, Option<StreamConfig>> committedRows) {
        var present = declarations.stream().flatMap(Option::stream).toList();
        var perSlice = present.isEmpty()
                       ? List.of(streamBindings(blueprintId, Option.none(), Map.of(), replication, committedRows))
                       : present.stream()
                                .map(toml -> streamBindings(blueprintId,
                                                            Option.some(toml),
                                                            Map.of(),
                                                            replication,
                                                            committedRows))
                                .toList();

        return Result.allOf(perSlice).flatMap(BlueprintServiceInstance::unionSliceBindings);
    }

    private static Result<StreamBindings> unionSliceBindings(List<StreamBindings> perSlice) {
        var rejected = perSlice.stream().flatMap(bindings -> bindings.rejected()
                                                                     .stream()).distinct().toList();
        var warnings = perSlice.stream().flatMap(bindings -> bindings.warnings()
                                                                     .stream()).distinct().toList();

        return ensureUnambiguousAliases(perSlice.stream()
                                                .flatMap(bindings -> bindings.bound()
                                                                             .stream())
                                                .distinct()
                                                .toList()).map(bound -> StreamBindings.streamBindings(bound,
                                                                                                      rejected,
                                                                                                      warnings));
    }

    private static Result<List<NamedAddress>> ensureUnambiguousAliases(List<NamedAddress> bindings) {
        var conflicts = conflictingAliases(bindings);

        return conflicts.isEmpty()
               ? Result.success(bindings)
               : StreamValidationFailures.streamValidationFailures(conflicts,
                                                                   List.of())
                                         .result();
    }

    private static List<StreamValidationFailure> conflictingAliases(List<NamedAddress> bindings) {
        return bindings.stream()
                       .collect(Collectors.groupingBy(NamedAddress::alias,
                                                      LinkedHashMap::new,
                                                      Collectors.toList()))
                       .entrySet()
                       .stream()
                       .filter(BlueprintServiceInstance::hasSeveralAddresses)
                       .map(BlueprintServiceInstance::aliasConflict)
                       .toList();
    }

    private static boolean hasSeveralAddresses(Map.Entry<String, List<NamedAddress>> declared) {
        return declared.getValue()
                       .size() > 1;
    }

    private static StreamValidationFailure aliasConflict(Map.Entry<String, List<NamedAddress>> declared) {
        var alias = declared.getKey();
        var addresses = declared.getValue().stream().map(NamedAddress::address).map(ResourceAddress::asString).toList();

        return StreamValidationFailure.streamValidationFailure("[streams." + alias + "]",
                                                               RULE_CONFLICTING_STREAM_DECLARATION,
                                                               "slices of this blueprint declare stream '" + alias
                                                              + "' at different addresses " + addresses
                                                              + "; an alias binds to exactly one address per blueprint, so the publish is"
                                                              + " refused rather than binding one of them");
    }

    @SuppressWarnings("JBCT-EX-01")
    private static Promise<Option<String>> readSliceResourcesToml(Location location) {
        return Promise.lift(Causes::fromThrowable, () -> readResourcesToml(location));
    }

    @SuppressWarnings("JBCT-EX-01")
    private static Option<String> readResourcesToml(Location location) throws IOException {
        try (var zip = new ZipInputStream(location.url().openStream())) {
            return findEntryText(zip, SLICE_RESOURCES_TOML);
        }
    }

    @SuppressWarnings("JBCT-EX-01")
    private static Option<String> findEntryText(ZipInputStream zip, String entryName) throws IOException {
        for (var entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry()) {
            if (entryName.equals(entry.getName())) {
                return Option.some(new String(zip.readAllBytes(), StandardCharsets.UTF_8));
            }
        }

        return Option.none();
    }

    private Promise<ExpandedBlueprint> storeBlueprintWithKey(AetherKey.AppBlueprintKey key,
                                                             ExpandedBlueprint expanded,
                                                             Map<Artifact, List<DeclaredRoute>> declaredRoutes,
                                                             KVCommand<AetherKey> streamBindings) {
        var attemptId = newAttemptId();
        var value = AppBlueprintValue.appBlueprintValue(expanded, false, attemptId, declaredRoutes, nextPublishTime());
        KVCommand<AetherKey> command = new Put<>(key, value);
        // #759 review round 2, BLOCKING 1: `publish(String dsl)` is a live republish path
        // (SliceRoutes.handleBlueprint) that bypasses buildAllCommands, so without this it kept the
        // same stale-outcome gap buildAllCommands already closed for publishFromArtifact — a DSL
        // republish of a previously FAILED/ROLLED_BACK id left that terminal record in place until
        // the new attempt's own terminal write. Bundled into the SAME batch as the Put for the same
        // reason as buildAllCommands's Remove: no FSM event is wired to DeploymentOutcomeKey, so
        // position within the batch is not load-bearing.
        // #963: same substitution as buildAllCommands — the stale terminal is replaced by a positive
        // IN_PROGRESS marking this attempt's start, in the SAME batch as the blueprint Put.
        KVCommand<AetherKey> outcomeStart = new Put<>(DeploymentOutcomeKey.deploymentOutcomeKey(expanded.id()),
                                                      startedOutcome(expanded.id(), attemptId));
        // #1066: the stream bindings ride the SAME batch as the blueprint Put, exactly as in
        // buildAllCommands. The FSM writes each slice's `SliceTargetKey` only after applying this
        // blueprint, so no node can see a slice target without its bindings — the ordering
        // `StreamAddressError` rests on when it treats missing bindings as fatal rather than retryable.
        var batch = new ArrayList<KVCommand<AetherKey>>(List.of(command, outcomeStart, streamBindings));
        var record = applyRecord(expanded, attemptId);

        record.onPresent(batch::add);

        return cluster.apply(batch)
                      .flatMap(_ -> confirmOutcomeStart(expanded, attemptId, 0))
                      .flatMap(stored -> confirmApplyRecord(stored, attemptId, record, 0));
    }

    private Promise<Unit> removeFromStore(AetherKey.AppBlueprintKey key) {
        KVCommand<AetherKey> command = new Remove<>(key);
        // #759 review round 2, BLOCKING 2: without this, a deleted blueprint's outcome record
        // survived forever — nothing ever clears DeploymentOutcomeKey for an id once its
        // AppBlueprintKey is removed, so a deleted id's last terminal outcome orphans permanently
        // and a later re-publish of the same id would (until BLOCKING 1/buildAllCommands) have
        // inherited it. Same batch as the AppBlueprintKey Remove for the same atomicity reason.
        var outcomeClear = new Remove<AetherKey>(DeploymentOutcomeKey.deploymentOutcomeKey(key.blueprintId()));

        return cluster.apply(List.of(command, outcomeClear))
                      .mapToUnit();
    }

    private Option<ExpandedBlueprint> extractBlueprint(AetherValue value) {
        return switch (value) {
            case AetherValue.AppBlueprintValue appValue -> Option.some(appValue.blueprint());
            default -> Option.none();
        };
    }
}
