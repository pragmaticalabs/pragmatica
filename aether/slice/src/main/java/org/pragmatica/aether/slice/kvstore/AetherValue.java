// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.kvstore;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.artifact.ArtifactBase;
import org.pragmatica.aether.artifact.Version;
import org.pragmatica.aether.slice.ConsistencyMode;
import org.pragmatica.aether.slice.ExecutionMode;
import org.pragmatica.aether.slice.SliceLoadingFailure;
import org.pragmatica.aether.slice.SliceLoadingFailure.Unrecognised;
import org.pragmatica.aether.slice.SliceState;
import org.pragmatica.aether.slice.StreamCompression;
import org.pragmatica.aether.slice.StreamConfig;
import org.pragmatica.aether.slice.StreamConfigChange;
import org.pragmatica.aether.slice.StreamDeclaration;
import org.pragmatica.aether.slice.blueprint.BlueprintId;
import org.pragmatica.aether.slice.resource.ResourceAddress;
import org.pragmatica.aether.slice.stream.OwnerEpoch;
import org.pragmatica.aether.slice.stream.StreamAddress;
import org.pragmatica.aether.slice.stream.StreamRegistryEntry;
import org.pragmatica.aether.slice.stream.StreamUid;
import org.pragmatica.aether.slice.blueprint.ExpandedBlueprint;
import org.pragmatica.aether.slice.generation.CursorScope;
import org.pragmatica.aether.slice.generation.Epoch;
import org.pragmatica.aether.slice.generation.RewindEpoch;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.drain.AcceptId;
import org.pragmatica.consensus.drain.DeadLife;
import org.pragmatica.consensus.drain.DrainEnd;
import org.pragmatica.consensus.drain.EndedAttempt;
import org.pragmatica.consensus.drain.OpenDrain;
import org.pragmatica.dht.api.CommunityId;
import org.pragmatica.dht.api.GcStamp;
import org.pragmatica.dht.api.RingId;
import org.pragmatica.cluster.state.kvstore.AssignmentTokenBearing;
import org.pragmatica.cluster.state.kvstore.CommunityFenced;
import org.pragmatica.cluster.state.kvstore.IncarnationFenced;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.EpochBearing;
import org.pragmatica.cluster.state.kvstore.GrowOnlyMergeable;
import org.pragmatica.cluster.state.kvstore.HolderBound;
import org.pragmatica.cluster.state.kvstore.HolderFenced;
import org.pragmatica.cluster.state.kvstore.OwnerFenced;
import org.pragmatica.cluster.state.kvstore.ScopedMonotonic;
import org.pragmatica.cluster.state.kvstore.LeaderAuthorized;
import org.pragmatica.cluster.state.kvstore.RestoreAuthority;
import org.pragmatica.cluster.state.kvstore.TransitionFenced;
import org.pragmatica.cluster.state.kvstore.VersionFenced;
import org.pragmatica.cluster.state.kvstore.WitnessedRemoval;
import org.pragmatica.hlc.HlcTimestamp;
import org.pragmatica.config.toml.PrintedKey;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Functions.Fn1;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Verify;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.serialization.Codec;
import org.pragmatica.serialization.CodecFor;

import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.some;


@Codec
@CodecFor(ExecutionMode.class)
@SuppressWarnings("JBCT-NAM-01")
public sealed interface AetherValue {
    /// The digest (size, MD5, SHA-1, SHA-256) of the content bound to one file of one coordinate, keyed by `AetherKey.ArtifactContentKey`
    /// (#1778), with the block manifest of that content (#420): `blocks` is ONE array of 32 * n bytes, the raw SHA-256
    /// block ids concatenated in chunk order (empty for a binding that carries no manifest). The applier keeps the FIRST
    /// committed value ([GrowOnlyMergeable]: a later write merges into the committed one and yields it unchanged), so the
    /// binding is decided once, by the consensus log.
    ///
    /// **Value equality (R-2).** A record's generated `equals` compares an array component by identity, and `KVStore`'s
    /// replay compares a stored value with the one it last delivered by `equals`, so every binding would be re-delivered
    /// as a changed put after a state transfer. This record therefore overrides `equals`, `hashCode` and `toString` over
    /// the array's contents, and copies the array on construction and on access.
    record ArtifactContentValue(long size, String md5, String sha1, String sha256, long deployedAt, byte[] blocks) implements AetherValue, GrowOnlyMergeable<ArtifactContentValue> {
        public ArtifactContentValue {
            blocks = blocks.clone();
        }

        /// A binding without a block manifest: `blocks` is empty.
        public ArtifactContentValue(long size, String md5, String sha1, String sha256, long deployedAt) {
            this(size, md5, sha1, sha256, deployedAt, new byte[0]);
        }

        @Override
        public byte[] blocks() {
            return blocks.clone();
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof ArtifactContentValue that
                   && sameDigest(that)
                   && deployedAt == that.deployedAt
                   && Arrays.equals(blocks, that.blocks);
        }

        @Override
        public int hashCode() {
            return 31 * Objects.hash(size, md5, sha1, sha256, deployedAt) + Arrays.hashCode(blocks);
        }

        @Override
        public String toString() {
            return "ArtifactContentValue[size=" + size
                 + ", md5=" + md5
                 + ", sha1=" + sha1
                 + ", sha256=" + sha256
                 + ", deployedAt=" + deployedAt
                 + ", blocks=" + HexFormat.of().formatHex(blocks)
                 + "]";
        }

        /// Whether `other` describes the same CONTENT: size, MD5, SHA-1 and SHA-256, not the deploy time. The deploy
        /// time is the FIRST proposer's, kept with the binding so that completing an interrupted write rewrites the
        /// file's metadata with its original time instead of a new one.
        public boolean sameDigest(ArtifactContentValue other) {
            return size == other.size
                   && md5.equals(other.md5)
                   && sha1.equals(other.sha1)
                   && sha256.equals(other.sha256);
        }

        @Override
        public ArtifactContentValue mergeInto(ArtifactContentValue committed) {
            return committed;
        }
    }

    /// One version of an artifact and whether it was archived (#1778).
    record ArtifactVersionEntry(String version, boolean archived) {}

    /// The versions of one artifact in the built-in artifact store, keyed by `AetherKey.ArtifactVersionsKey`
    /// (#1778). A grow-only set: the applier MERGES a written value into the committed one
    /// ([GrowOnlyMergeable]), the merge is a union that takes the higher state per version
    /// (`present < archived`), so concurrent publishes are folded in consensus order and no writer can lose
    /// another's version or un-archive one. A writer sends only what it adds: [#added] or [#archived].
    record ArtifactVersionsValue(List<ArtifactVersionEntry> entries, int maxLive) implements AetherValue, GrowOnlyMergeable<ArtifactVersionsValue> {
        /// The default bound on the PRESENT (not archived) versions of one artifact; `[slice] artifact_max_versions`.
        public static final int DEFAULT_MAX_LIVE = 10_000;

        public ArtifactVersionsValue {
            entries = entries.stream().sorted(Comparator.comparing(ArtifactVersionEntry::version)).toList();
        }

        public static ArtifactVersionsValue added(String version) {
            return added(version, DEFAULT_MAX_LIVE);
        }

        /// `maxLive` is the writer's bound; the applier enforces it on THIS command, so every replica decides alike.
        public static ArtifactVersionsValue added(String version, int maxLive) {
            return new ArtifactVersionsValue(List.of(new ArtifactVersionEntry(version, false)), maxLive);
        }

        public static ArtifactVersionsValue archived(String version) {
            return archived(version, DEFAULT_MAX_LIVE);
        }

        public static ArtifactVersionsValue archived(String version, int maxLive) {
            return new ArtifactVersionsValue(List.of(new ArtifactVersionEntry(version, true)), maxLive);
        }

        public static ArtifactVersionsValue empty() {
            return new ArtifactVersionsValue(List.of(), DEFAULT_MAX_LIVE);
        }

        /// Monotone merge. A version already in the set only moves up (`present < archived`); an ARCHIVED entry is
        /// always accepted (it never adds a present version); a NEW present version is accepted only while the
        /// committed set holds fewer than `maxLive` present versions, otherwise it is NOT added. A present version is
        /// never dropped and an archived one never un-archived, so the bound only ever refuses growth, loudly: the
        /// writer re-reads the committed set and reports the refusal.
        @Override
        public ArtifactVersionsValue mergeInto(ArtifactVersionsValue committed) {
            var merged = new TreeMap<String, Boolean>();

            committed.entries().forEach(entry -> merged.put(entry.version(), entry.archived()));
            entries.forEach(entry -> mergeEntry(merged, entry));

            return new ArtifactVersionsValue(merged.entrySet()
                                                   .stream()
                                                   .map(entry -> new ArtifactVersionEntry(entry.getKey(),
                                                                                          entry.getValue()))
                                                   .toList(),
                                             maxLive);
        }

        private void mergeEntry(TreeMap<String, Boolean> merged, ArtifactVersionEntry entry) {
            if (merged.containsKey(entry.version()) || entry.archived() || liveIn(merged) < maxLive) {
                merged.merge(entry.version(), entry.archived(), Boolean::logicalOr);
            }
        }

        private static long liveIn(TreeMap<String, Boolean> merged) {
            return merged.values()
                         .stream()
                         .filter(archived -> !archived)
                         .count();
        }

        /// Whether `version` is in the set, archived or not.
        public boolean contains(String version) {
            return entries.stream()
                          .anyMatch(entry -> entry.version()
                                                  .equals(version));
        }

        /// Whether a NEW present version could be added under `maxLive`.
        public boolean hasRoom(int maxLive) {
            return live().size() < maxLive;
        }

        /// Whether `version` is in the set and flagged archived.
        public boolean isArchived(String version) {
            return entries.stream()
                          .anyMatch(entry -> entry.archived() && entry.version()
                                                                      .equals(version));
        }

        /// The versions that are present and not archived, in version-string order.
        public List<String> live() {
            return entries.stream()
                          .filter(entry -> !entry.archived())
                          .map(ArtifactVersionEntry::version)
                          .toList();
        }
    }

    record SliceTargetValue(Version currentVersion,
                            int targetInstances,
                            int minInstances,
                            Option<BlueprintId> owningBlueprint,
                            String placement,
                            long updatedAt,
                            Option<Integer> maxInstances,
                            Option<Double> scaleUpThreshold,
                            Option<Double> scaleDownThreshold) implements AetherValue {
        private static final String DEFAULT_PLACEMENT = "CORE_ONLY";

        public SliceTargetValue {
            if (placement == null || placement.isEmpty()) {
                placement = DEFAULT_PLACEMENT;
            }

            if (maxInstances == null) {
                maxInstances = none();
            }

            if (scaleUpThreshold == null) {
                scaleUpThreshold = none();
            }

            if (scaleDownThreshold == null) {
                scaleDownThreshold = none();
            }
        }

        /// Backward-compatible constructor — pre-existing call sites pass the six historical fields;
        /// the per-slice autoscaler overrides (#424) default to `none()`. Mirrors the trailing-field
        /// backward-compat idiom used across `AetherValue` (cf. `AppBlueprintValue`,
        /// `ProvisioningSlotValue`).
        public SliceTargetValue(Version currentVersion,
                                int targetInstances,
                                int minInstances,
                                Option<BlueprintId> owningBlueprint,
                                String placement,
                                long updatedAt) {
            this(currentVersion,
                 targetInstances,
                 minInstances,
                 owningBlueprint,
                 placement,
                 updatedAt,
                 none(),
                 none(),
                 none());
        }

        /// Creation factories. Every overload below that takes no explicit `placement` fixes it to
        /// [#DEFAULT_PLACEMENT], so they are usable only where there is no existing placement to
        /// carry — the first write for a slice nothing has placed yet.
        ///
        /// A producer rebuilding a value it has already observed must not use them. Resetting an
        /// operator's placement is not merely a bookkeeping loss: the reset value is acted on, and
        /// the slice is re-allocated under the default (#937). Rebuild through the `with*` methods
        /// instead — they thread every unchanged component through by construction, which is what
        /// makes this class of loss inexpressible rather than merely absent. #698 (owner), #936
        /// (`minInstances`) and #937 (`placement`) were three instances of it at one such producer;
        /// `ClusterDeploymentState.handleAppBlueprintChange` was a second (#983) and now rebuilds through
        /// [#withBlueprintDeclaration].
        public static SliceTargetValue sliceTargetValue(Version version, int instances, Option<BlueprintId> owner) {
            return new SliceTargetValue(version,
                                        instances,
                                        defaultMinInstances(instances),
                                        owner,
                                        DEFAULT_PLACEMENT,
                                        System.currentTimeMillis(),
                                        none(),
                                        none(),
                                        none());
        }

        public static SliceTargetValue sliceTargetValue(Version version, int instances) {
            return new SliceTargetValue(version,
                                        instances,
                                        defaultMinInstances(instances),
                                        none(),
                                        DEFAULT_PLACEMENT,
                                        System.currentTimeMillis(),
                                        none(),
                                        none(),
                                        none());
        }

        public static SliceTargetValue sliceTargetValue(Version version, int instances, int minInstances) {
            return new SliceTargetValue(version,
                                        instances,
                                        minInstances,
                                        none(),
                                        DEFAULT_PLACEMENT,
                                        System.currentTimeMillis(),
                                        none(),
                                        none(),
                                        none());
        }

        public static SliceTargetValue sliceTargetValue(Version version,
                                                        int instances,
                                                        int minInstances,
                                                        Option<BlueprintId> owner) {
            return new SliceTargetValue(version,
                                        instances,
                                        minInstances,
                                        owner,
                                        DEFAULT_PLACEMENT,
                                        System.currentTimeMillis(),
                                        none(),
                                        none(),
                                        none());
        }

        public static SliceTargetValue sliceTargetValue(Version version,
                                                        int instances,
                                                        int minInstances,
                                                        String placement) {
            return new SliceTargetValue(version,
                                        instances,
                                        minInstances,
                                        none(),
                                        placement,
                                        System.currentTimeMillis(),
                                        none(),
                                        none(),
                                        none());
        }

        /// Deploy-time factory (#424) carrying the per-slice autoscaler overrides —
        /// `maxInstances` bounds scale-up; the threshold overrides win over the cluster tier.
        public static SliceTargetValue sliceTargetValue(Version version,
                                                        int instances,
                                                        int minInstances,
                                                        Option<BlueprintId> owner,
                                                        Option<Integer> maxInstances,
                                                        Option<Double> scaleUpThreshold,
                                                        Option<Double> scaleDownThreshold) {
            return new SliceTargetValue(version,
                                        instances,
                                        minInstances,
                                        owner,
                                        DEFAULT_PLACEMENT,
                                        System.currentTimeMillis(),
                                        maxInstances,
                                        scaleUpThreshold,
                                        scaleDownThreshold);
        }

        /// #1497 — the one availability floor for every writer that has no explicit value: `ceil(n/2)`, the
        /// blueprint default. CLI/REST deploy, `addSliceTargetCommand` and rollback used to write
        /// `minInstances == instances`; the #1488 drain guard then could never drain an owner of such a slice,
        /// so a surplus drain deferred forever. `minInstances` also feeds the autoscaler's floor, but the
        /// autoscaler never scales a slice below 3 (#1495: its floor is `max(minInstances, 3)`), so a slice
        /// deployed with 3 instances stays at 3.
        public static int defaultMinInstances(int instances) {
            return Math.ceilDiv(instances, 2);
        }

        public int effectiveMinInstances() {
            return Math.max(1, minInstances);
        }

        public String effectivePlacement() {
            return placement;
        }

        public SliceTargetValue withInstances(int newCount) {
            return new SliceTargetValue(currentVersion,
                                        newCount,
                                        minInstances,
                                        owningBlueprint,
                                        placement,
                                        System.currentTimeMillis(),
                                        maxInstances,
                                        scaleUpThreshold,
                                        scaleDownThreshold);
        }

        public SliceTargetValue withPlacement(String newPlacement) {
            return new SliceTargetValue(currentVersion,
                                        targetInstances,
                                        minInstances,
                                        owningBlueprint,
                                        newPlacement,
                                        System.currentTimeMillis(),
                                        maxInstances,
                                        scaleUpThreshold,
                                        scaleDownThreshold);
        }

        /// Re-applies a republished blueprint onto this committed value: version, `minInstances`, owner and the
        /// autoscaler overrides come from the blueprint, while `placement`, which a blueprint cannot express, and
        /// `targetInstances`, the scale the slice is running at, are carried (#983). Both are carried by
        /// construction rather than by a caller remembering to.
        ///
        /// The carried count is clamped into the NEW bounds: `[minimumInstances, maxInstancesOverride]`. A count
        /// the new bounds exclude moves to the nearest bound; where the bounds contradict each other
        /// (`min > max`) the minimum wins. The declared instance count applies only to a first deploy, which has
        /// no committed value and so does not come through here.
        public SliceTargetValue withBlueprintDeclaration(Version version,
                                                         int minimumInstances,
                                                         Option<BlueprintId> owner,
                                                         Option<Integer> maxInstancesOverride,
                                                         Option<Double> scaleUpOverride,
                                                         Option<Double> scaleDownOverride) {
            var cappedAtMax = maxInstancesOverride.map(max -> Math.min(targetInstances, max)).or(targetInstances);

            return new SliceTargetValue(version,
                                        Math.max(minimumInstances, cappedAtMax),
                                        minimumInstances,
                                        owner,
                                        placement,
                                        System.currentTimeMillis(),
                                        maxInstancesOverride,
                                        scaleUpOverride,
                                        scaleDownOverride);
        }

        public SliceTargetValue withVersion(Version newVersion) {
            return new SliceTargetValue(newVersion,
                                        targetInstances,
                                        minInstances,
                                        owningBlueprint,
                                        placement,
                                        System.currentTimeMillis(),
                                        maxInstances,
                                        scaleUpThreshold,
                                        scaleDownThreshold);
        }
    }

    /// `registerOnly` semantically signals that this blueprint was registered via
    /// `/api/blueprints/publish` (not `/api/blueprints/deploy`). The publish endpoint
    /// stores the blueprint definition for use by a future strategy-based deploy upgrade
    /// without immediately making it the active version. Consumed by
    /// `ClusterDeploymentState.handleAppBlueprintChange`, which suppresses the
    /// `SliceTargetValue` Put when `registerOnly && existing SliceTargetValue present`.
    ///
    /// `attemptId` (#972) names the publish that wrote this value. Every publish stamps a fresh one, and
    /// every terminal [DeploymentOutcomeValue] carries the attempt it closes, so a terminal can be
    /// attributed to the apply it describes. A terminal whose `attemptId` differs from the committed
    /// blueprint's describes an EARLIER apply of the same id, and `ClusterDeploymentState` reads it as
    /// "this apply is not yet terminal". [#NO_ATTEMPT] is the value of the convenience forms, which
    /// production publish paths never use.
    ///
    /// `declaredRoutes` (#3389) names the HTTP routes each artifact of the blueprint declares, from the slices' topologies at
    /// preflight; the leader declares them in the route table ([DeclaredRouteValue]). The convenience forms leave it empty. It
    /// is a wire field with no compatibility shim: pre-GA, a mixed-version cluster is not supported.
    ///
    /// `publishedAt` (#4049) orders the publishes of a base and nothing else, so every factory asks for it. Every publish, also of the same
    /// version, takes it anew: the clock of the publishing node, or the newest stored one + 1 when that is later. It can run ahead of the
    /// clock, so it is no time to measure with. A rollback's restore keeps the one of the publish it restores.
    record AppBlueprintValue(ExpandedBlueprint blueprint,
                             boolean registerOnly,
                             String attemptId,
                             Map<Artifact, List<DeclaredRoute>> declaredRoutes,
                             long publishedAt) implements AetherValue {
        /// The attempt id of a value written without one. Two such values attribute to each other.
        public static final String NO_ATTEMPT = "";

        public AppBlueprintValue {
            declaredRoutes = copyOfRoutes(declaredRoutes);
        }

        public static AppBlueprintValue appBlueprintValue(ExpandedBlueprint blueprint, long publishedAt) {
            return new AppBlueprintValue(blueprint, false, NO_ATTEMPT, Map.of(), publishedAt);
        }

        public static AppBlueprintValue appBlueprintValue(ExpandedBlueprint blueprint,
                                                          boolean registerOnly,
                                                          long publishedAt) {
            return new AppBlueprintValue(blueprint, registerOnly, NO_ATTEMPT, Map.of(), publishedAt);
        }

        public static AppBlueprintValue appBlueprintValue(ExpandedBlueprint blueprint,
                                                          boolean registerOnly,
                                                          String attemptId,
                                                          long publishedAt) {
            return new AppBlueprintValue(blueprint, registerOnly, attemptId, Map.of(), publishedAt);
        }

        public static AppBlueprintValue appBlueprintValue(ExpandedBlueprint blueprint,
                                                          boolean registerOnly,
                                                          String attemptId,
                                                          Map<Artifact, List<DeclaredRoute>> declaredRoutes,
                                                          long publishedAt) {
            return new AppBlueprintValue(blueprint, registerOnly, attemptId, declaredRoutes, publishedAt);
        }

        private static Map<Artifact, List<DeclaredRoute>> copyOfRoutes(Map<Artifact, List<DeclaredRoute>> routes) {
            return routes.entrySet()
                         .stream()
                         .collect(Collectors.toUnmodifiableMap(Map.Entry::getKey,
                                                               entry -> List.copyOf(entry.getValue())));
        }
    }

    /// Durable terminal outcome of one blueprint's deployment attempt, keyed by
    /// `AetherKey.DeploymentOutcomeKey`. Written by `ClusterDeploymentState` at the FSM's terminal
    /// transitions (full deployment, ALL_OR_NOTHING rollback) and never removed when the blueprint's
    /// own `AppBlueprintValue` is torn down — this is the record of what happened, not part of the
    /// blueprint's active configuration, so it survives rollback and remains readable via
    /// `BlueprintService.lastOutcome` after `GET /api/blueprints/status/{id}` would otherwise 404.
    ///
    /// `timestampMs` is passed in explicitly (no internal `System.currentTimeMillis()` default,
    /// unlike `SchemaVersionValue`) so the FSM call site can supply `ClusterDeploymentContext.nowMs()`
    /// — the same test-controllable clock already used for this class's `DeploymentFailed` event
    /// timestamps, keeping both artifacts of one failure event on one clock read.
    record DeploymentOutcomeValue(DeploymentOutcomeStatus status,
                                  List<String> failingSlices,
                                  String cause,
                                  long timestampMs,
                                  long outcomeVersion,
                                  String attemptId) implements AetherValue, VersionFenced {
        /// The first version of a chain — the value written when no outcome record is committed yet.
        /// The applier does not fence a first write (there is no chain to fence), so this constant is
        /// what every write against an absent key carries.
        public static final long FIRST_VERSION = 1L;

        public DeploymentOutcomeValue {
            failingSlices = List.copyOf(failingSlices);
        }

        /// #972 — whether this record describes the publish attempt `attemptId`, i.e. the attempt of
        /// the committed `AppBlueprintValue`. A record that does not describes an earlier apply of the
        /// same blueprint id.
        public boolean describesAttempt(String attemptId) {
            return this.attemptId.equals(attemptId);
        }

        /// Lost-update fence version (RFC-0018, #570) — added for #805 item 2.
        ///
        /// `recordBestEffortFailureOutcome` merges a newly-failed slice into this record by READING
        /// the committed value and PUTTING a merged one. The read happens when the command is built;
        /// the Put applies later, after consensus. Two BEST_EFFORT slice failures that are both
        /// in flight before either applies therefore both read the same base and each Put the other's
        /// id away: the Put decided first is lost. `RabiaEngine.pendingBatches` is ordered by batch id,
        /// which starts with the submission time (#4333), so the older one is proposed first, as a
        /// preference and not a guarantee. This happens on the happy path, not only in a narrow window
        /// needing a failed consensus round.
        ///
        /// Fencing the record makes the applier reject the second writer instead of letting it
        /// silently overwrite the first. Rejection alone does not preserve the id — the write is
        /// simply dropped — so the merge path pairs this with a bounded re-read-and-retry after its
        /// apply resolves, which is the confirmation protocol [VersionFenced] itself prescribes.
        ///
        /// **Every writer of this record must derive its version from the CURRENT committed value and
        /// bump by exactly one.** `ClusterDeploymentState.Active.nextOutcomeVersion` is that
        /// derivation; all four production write sites go through it.
        @Override
        public long fenceVersion() {
            return outcomeVersion;
        }

        /// First-write forms, carrying [#FIRST_VERSION]. Correct only against an absent key — a
        /// writer that may find a committed record must use the version-carrying overload, because
        /// the applier rejects any non-successor write.
        /// #963 — written by `BlueprintService` in the SAME consensus batch as the blueprint's own
        /// `AppBlueprintKey` Put, replacing the bare `Remove` that used to clear a stale terminal.
        /// It clears the stale record exactly as the `Remove` did AND records that this attempt
        /// started, so "no terminal yet" becomes a positive fact instead of an absence.
        ///
        /// `startedAtMs` is the apply's start, not a terminal's timestamp — it is what any
        /// deadline-based abandonment must measure from.
        ///
        /// **MERGE #956 (#805 item 2):** this record became [VersionFenced] while #963 was in
        /// flight, so the first-write form below is correct ONLY against an absent key. The publish
        /// paths that call it write over a POSSIBLY-COMMITTED record — clearing a stale terminal is
        /// their whole purpose — so they must use the version-carrying overload, or the applier
        /// rejects the write and the stale terminal survives. `BlueprintService.nextOutcomeVersion`
        /// is that derivation.
        public static DeploymentOutcomeValue inProgress(long startedAtMs) {
            return inProgress(startedAtMs, FIRST_VERSION);
        }

        public static DeploymentOutcomeValue inProgress(long startedAtMs, long outcomeVersion) {
            return inProgress(startedAtMs, outcomeVersion, AppBlueprintValue.NO_ATTEMPT);
        }

        public static DeploymentOutcomeValue inProgress(long startedAtMs, long outcomeVersion, String attemptId) {
            return new DeploymentOutcomeValue(DeploymentOutcomeStatus.IN_PROGRESS,
                                              List.of(),
                                              "",
                                              startedAtMs,
                                              outcomeVersion,
                                              attemptId);
        }

        public static DeploymentOutcomeValue succeeded(long timestampMs) {
            return succeeded(timestampMs, FIRST_VERSION);
        }

        public static DeploymentOutcomeValue failed(List<String> failingSlices, String cause, long timestampMs) {
            return failed(failingSlices, cause, timestampMs, FIRST_VERSION);
        }

        public static DeploymentOutcomeValue rolledBack(List<String> failingSlices, String cause, long timestampMs) {
            return rolledBack(failingSlices, cause, timestampMs, FIRST_VERSION);
        }

        public static DeploymentOutcomeValue succeeded(long timestampMs, long outcomeVersion) {
            return succeeded(timestampMs, outcomeVersion, AppBlueprintValue.NO_ATTEMPT);
        }

        public static DeploymentOutcomeValue succeeded(long timestampMs, long outcomeVersion, String attemptId) {
            return new DeploymentOutcomeValue(DeploymentOutcomeStatus.SUCCEEDED,
                                              List.of(),
                                              "",
                                              timestampMs,
                                              outcomeVersion,
                                              attemptId);
        }

        public static DeploymentOutcomeValue failed(List<String> failingSlices,
                                                    String cause,
                                                    long timestampMs,
                                                    long outcomeVersion) {
            return failed(failingSlices, cause, timestampMs, outcomeVersion, AppBlueprintValue.NO_ATTEMPT);
        }

        public static DeploymentOutcomeValue failed(List<String> failingSlices,
                                                    String cause,
                                                    long timestampMs,
                                                    long outcomeVersion,
                                                    String attemptId) {
            return new DeploymentOutcomeValue(DeploymentOutcomeStatus.FAILED,
                                              failingSlices,
                                              cause,
                                              timestampMs,
                                              outcomeVersion,
                                              attemptId);
        }

        public static DeploymentOutcomeValue rolledBack(List<String> failingSlices,
                                                        String cause,
                                                        long timestampMs,
                                                        long outcomeVersion) {
            return rolledBack(failingSlices, cause, timestampMs, outcomeVersion, AppBlueprintValue.NO_ATTEMPT);
        }

        public static DeploymentOutcomeValue rolledBack(List<String> failingSlices,
                                                        String cause,
                                                        long timestampMs,
                                                        long outcomeVersion,
                                                        String attemptId) {
            return new DeploymentOutcomeValue(DeploymentOutcomeStatus.ROLLED_BACK,
                                              failingSlices,
                                              cause,
                                              timestampMs,
                                              outcomeVersion,
                                              attemptId);
        }
    }

    /// `FAILED` — the blueprint's own slices never reached ACTIVE and there was no previous
    /// blueprint to fall back to (`unloadBlueprintSlices`'s path), OR a BEST_EFFORT partial deploy
    /// left one or more slices permanently failed while the rest stayed up
    /// (`recordBestEffortFailureOutcome`'s path — `failingSlices` accumulates across independent
    /// failures in the same blueprint rather than being overwritten by the last one). `ROLLED_BACK`
    /// — a previous blueprint existed and was restored in this blueprint's place
    /// (`restorePreviousBlueprint`'s path); kept distinct from `FAILED` because a caller needs to
    /// know whether the failure left the deployment empty or reverted it to a known-good prior
    /// version.
    ///
    /// #760/#724 review round 2 item g: this record is written only at the specific terminal points
    /// enumerated above and in `recordSucceededOutcome`. A blueprint deployment that never reaches
    /// any of them — the FSM host crashes mid-flight before a terminal `submitBatch`/`apply` call is
    /// even issued, or a deployment simply never resolves (no further `NodeArtifactPutReceived`
    /// events ever arrive, no deterministic or transient failure is ever reported) — leaves NO
    /// `DeploymentOutcomeKey` entry at all. Absence of a key is therefore NOT equivalent to any of
    /// the three statuses below; it means "no attempt reached a terminal write," which is
    /// indistinguishable, from this record alone, from "no attempt was ever made."
    @Codec
    enum DeploymentOutcomeStatus {
        SUCCEEDED,
        FAILED,
        ROLLED_BACK,
        /// #963 — the apply has STARTED and has not reached a terminal.
        ///
        /// Position, corrected at the #963/#964 merge: this constant is inserted BEFORE `UNKNOWN`,
        /// not appended at the end. #963 authored it as an append, which was the only safe position
        /// while the enum ended at `ROLLED_BACK`; #964 then added a trailing sentinel.
        ///
        /// The reason it must go here is MECHANICAL, not a wire-safety argument:
        /// `CodecProcessor.validateEnumSentinel` refuses to generate a codec for a `@Codec` enum whose
        /// last constant is not `UNKNOWN`, so appending past the sentinel is a BUILD ERROR (pinned by
        /// `enumCodec_failsCompilation_whenSentinelIsNotLast`). At DECODE both orderings are equally
        /// safe at one-version skew — inserted-before lands on the old sentinel's ordinal and reads as
        /// `UNKNOWN` in range; appended-after lands past `values().length` and reads as `UNKNOWN` out
        /// of range. Stated this way because two earlier drafts of this note argued from a node state
        /// instead, and both were false: the only build that reads ordinal 3 as `UNKNOWN` is #964
        /// WITHOUT #963, and #963 merged first, so that node never exists.
        ///
        /// Only this position claim changed. #963's analysis below is theirs, unaltered.
        ///
        /// This is the record that makes deployment permanence gate on PRESENCE rather than absence.
        /// The paragraph above on this class already warned that an absent key "means 'no attempt
        /// reached a terminal write,' which is indistinguishable, from this record alone, from 'no
        /// attempt was ever made.'" Five rounds of #924 each condemned a deployment on that
        /// indistinguishable absence. Written at apply START, where the writer is guaranteed to run
        /// and lands atomically with the `AppBlueprintKey` Put, rather than at completion, where it
        /// may never run at all.
        IN_PROGRESS,
        /// Wire sentinel (#964): an ordinal this node cannot name decodes here instead of throwing.
        /// Never SUCCEEDED; reported as an unreadable outcome rather than a successful one.
        /// Must stay LAST -- a new constant appended after it, or inserted before it, is read as
        /// UNKNOWN by an older node either way.
        UNKNOWN
    }

    record SliceNodeValue(SliceState state, Option<String> failureReason, boolean fatal, long transitionedAt) implements AetherValue {
        public static SliceNodeValue sliceNodeValue(SliceState state) {
            return new SliceNodeValue(state, none(), false, defaultTransitionedAt(state));
        }

        public static SliceNodeValue sliceNodeValue(SliceState state, long transitionedAt) {
            return new SliceNodeValue(state, none(), false, transitionedAt);
        }

        /// #930 — `unrecognised` is the permanence this raise site declares for a cause the
        /// classifier does not recognise. There is no single-argument form: the `fatal` flag this
        /// builds crosses consensus and decides whether the leader rolls a blueprint back, so a
        /// raise site must state its intent rather than inherit one.
        public static SliceNodeValue failedSliceNodeValue(Cause cause, Unrecognised unrecognised) {
            var classified = SliceLoadingFailure.classify(cause, unrecognised);

            return new SliceNodeValue(SliceState.FAILED,
                                      Option.option(classified.message()),
                                      classified.isFatal(),
                                      0L);
        }

        private static long defaultTransitionedAt(SliceState state) {
            return state.isTransitional()
                   ? System.currentTimeMillis()
                   : 0L;
        }
    }

    record EndpointValue(NodeId nodeId) implements AetherValue {
        public static EndpointValue endpointValue(NodeId nodeId) {
            return new EndpointValue(nodeId);
        }
    }

    /// The row one instance of a topic subscriber writes (#1448 made it node-scoped).
    ///
    /// `tier` is the delivery tier the subscriber's handler REQUIRES (#1337), read by the publisher before it delivers and by
    /// the operator. It was added under a NEW wire tag (2169): tag 1655 still decodes the previous shape
    /// ([LegacyTopicSubscriptionValue]) as a row whose tier is [TopicTier#UNDECLARED].
    record TopicSubscriptionValue(NodeId nodeId, TopicTier tier) implements AetherValue {
        /// A row that states no requirement; what a row written before the tier existed means, and what a writer that does
        /// not know the handler's shape writes.
        public static TopicSubscriptionValue topicSubscriptionValue(NodeId nodeId) {
            return new TopicSubscriptionValue(nodeId, TopicTier.UNDECLARED);
        }

        public static TopicSubscriptionValue topicSubscriptionValue(NodeId nodeId, TopicTier tier) {
            return new TopicSubscriptionValue(nodeId, tier);
        }
    }

    /// The delivery tier recorded on a topic row (#1337): on a [TopicSubscriptionValue] what the subscriber's handler REQUIRES, on a
    /// [TopicPublisherValue] what the publisher DELIVERS on.
    ///
    /// Only [#DURABLE] constrains anything: it is a handler that takes the delivery context
    /// ([org.pragmatica.aether.slice.topic.ContextualEvent]), which an ephemeral delivery cannot build because it carries no
    /// envelope. A bare handler works on either tier and records [#ANY]; a row that predates the field, or whose writer could not
    /// tell, records [#UNDECLARED]. Readers treat [#UNDECLARED], [#ANY] and [#UNKNOWN] alike: no requirement.
    @Codec
    enum TopicTier {
        /// No tier recorded: a row written before the field existed, or by a writer that could not tell.
        UNDECLARED,
        /// A bare handler: works on either tier.
        ANY,
        /// A context-carrying handler: needs the envelope only durable delivery carries. For a PUBLISHER row: a durable topic.
        DURABLE,
        /// PUBLISHER rows only: the topic is delivered on the ephemeral tier (RPC fan-out, no envelope).
        EPHEMERAL,
        /// Wire sentinel (#964): an ordinal this node cannot name decodes here instead of throwing. Imposes no requirement.
        /// Must stay LAST -- a new constant appended after it, or inserted before it, is read as UNKNOWN by an older node either way.
        UNKNOWN;
        /// Whether a subscriber recording this tier cannot be served by an ephemeral publisher.
        public boolean requiresDurable() {
            return this == DURABLE;
        }
        /// Whether a publisher recording this tier delivers on the ephemeral tier.
        public boolean deliversEphemeral() {
            return this == EPHEMERAL;
        }
    }

    /// The row one instance of a topic PUBLISHER writes while its slice is deployed (#1337): the topic it publishes (the key's
    /// address) and the tier it delivers on. It is what lets a durable-needing subscriber that arrives AFTER an ephemeral publisher be
    /// refused at activation, and a publisher that arrives after such a subscriber be refused too.
    ///
    /// It lives exactly as long as the publishing slice instance: written when the slice activates, removed when it unloads
    /// ([org.pragmatica.aether.slice.kvstore.AetherKey.TopicPublisherKey] is node-scoped, like the subscription row, so one instance's
    /// unload removes only its own row), and removed for a node that is gone with the rest of its per-deployment rows.
    record TopicPublisherValue(NodeId nodeId, TopicTier tier) implements AetherValue {
        public static TopicPublisherValue topicPublisherValue(NodeId nodeId, TopicTier tier) {
            return new TopicPublisherValue(nodeId, tier);
        }
    }

    record ScheduledTaskValue(NodeId registeredBy, String interval, String cron, ExecutionMode executionMode) implements AetherValue {
        public static ScheduledTaskValue intervalTask(NodeId registeredBy,
                                                      String interval,
                                                      ExecutionMode executionMode) {
            return new ScheduledTaskValue(registeredBy, interval, "", executionMode);
        }

        public static ScheduledTaskValue cronTask(NodeId registeredBy, String cron, ExecutionMode executionMode) {
            return new ScheduledTaskValue(registeredBy, "", cron, executionMode);
        }

        public boolean isInterval() {
            return ! interval.isEmpty();
        }

        public boolean isCron() {
            return ! cron.isEmpty();
        }
    }

    /// One node lease renewal (#2981 §2.1), stored under [AetherKey.NodeLeaseKey]. `seq` rises with every renewal the node
    /// submits, so no two renewals are content-identical and none merges with another; the submitter matches the delivered
    /// `seq` against the renewals it has in flight to learn which submission time the delivery anchors.
    record NodeLeaseValue(long seq) implements AetherValue {
        public static NodeLeaseValue nodeLeaseValue(long seq) {
            return new NodeLeaseValue(seq);
        }
    }

    /// The single-row lifecycle of one node (membership §7.2, plan lane L1): its [NodePhase], the process fence, its drain
    /// and where it was placed. Wave 1 defines the type only; nothing writes it until the leader's membership writes land.
    ///
    /// **Fence.** `recordEpoch` starts at 1 on creation and rises by exactly one on EVERY committed mutation, a phase
    /// change or an in-phase update, so it is the row's [VersionFenced] chain: invariant RecordEpochStepMonotonic, enforced
    /// by the one applier arm of [VersionFenced] (a write is applied only as the immediate successor of the committed row;
    /// an equal epoch and a jump are both refused). The type states no second check of it.
    ///
    /// **Holder.** The row is [HolderFenced] so the same arm family can bind a lease to the process life that holds it.
    /// [#fenceHolder] is the text of the live `bootToken` while the phase [NodePhase#holdsLife] (`ADMITTED`, `ACTIVE`,
    /// `DRAINING`) and a marker no token can equal in every other case, including a live phase with no token. The row never
    /// gives a hold up: [#fenceReleases] is always false, so the holder token gates no write of this row itself.
    ///
    /// `leaseExpiresAtMs` is not here: the lease is self-written under its own key (membership §7.2, F-2).
    ///
    /// **Wave 1 populates only the core default.** `communityId`, `storageId`, `placement`, `drain`, `drainOutcome`, `replacedBy`
    /// and `freedAtMs` are `Option.none()` until their writers land; the fields are here now because the §7.2 shape fixes the
    /// record, and a later field addition is a wire break.
    record NodeRecordValue(long recordEpoch,
                           NodePhase phase,
                           NodeRecordRole role,
                           Option<CommunityId> communityId,
                           Option<StorageId> storageId,
                           Option<NodePlacement> placement,
                           Option<BootToken> bootToken,
                           Option<DrainSpec> drain,
                           Option<DrainOutcome> drainOutcome,
                           Option<NodeId> replacedBy,
                           long phaseEnteredAtMs,
                           int reapAttempts,
                           Option<Long> freedAtMs) implements AetherValue, HolderFenced {
        /// The holder token of a row that holds no process life. A boot token is rendered as a decimal number, so no
        /// token can equal this text.
        public static final String NO_HOLDER = "none";

        public static NodeRecordValue nodeRecordValue(long recordEpoch,
                                                      NodePhase phase,
                                                      NodeRecordRole role,
                                                      Option<CommunityId> communityId,
                                                      Option<StorageId> storageId,
                                                      Option<NodePlacement> placement,
                                                      Option<BootToken> bootToken,
                                                      Option<DrainSpec> drain,
                                                      Option<DrainOutcome> drainOutcome,
                                                      Option<NodeId> replacedBy,
                                                      long phaseEnteredAtMs,
                                                      int reapAttempts,
                                                      Option<Long> freedAtMs) {
            return new NodeRecordValue(recordEpoch,
                                       phase,
                                       role,
                                       communityId,
                                       storageId,
                                       placement,
                                       bootToken,
                                       drain,
                                       drainOutcome,
                                       replacedBy,
                                       phaseEnteredAtMs,
                                       reapAttempts,
                                       freedAtMs);
        }

        @Override
        public long fenceVersion() {
            return recordEpoch;
        }

        @Override
        public String fenceHolder() {
            return phase.holdsLife()
                   ? bootToken.map(BootToken::asHolderToken)
                              .or(NO_HOLDER)
                   : NO_HOLDER;
        }

        @Override
        public boolean fenceReleases() {
            return false;
        }
    }

    /// The committed state of one ring across leader activations (membership A-6), stored under [AetherKey.RingStateKey]: the ring's
    /// `ringEpoch`, the last `drainSeq` it assigned and its push-lease [RingFence]. A new leader process has no memory of them, so each is
    /// committed state, read at activation. `MembershipSlice` writes and reads the GLOBAL row (lane L5b2), unarmed until lane L7.
    ///
    /// **`lastDrainSeq` is a counter, not a derivation:** a value recomputed from the ring's records falls once no drain is in progress, and
    /// a fallen counter re-issues a `drainSeq` a receiver already accepted.
    ///
    /// **GLOBAL carries no `ringEpoch` (C-L5B-3, am.1 (1)-(2)).** `GlobalRingAuthority` is the one writer of GLOBAL ring epochs, so the
    /// GLOBAL row carries only `lastDrainSeq` and `fence`, and its `ringEpoch` is absent on the wire, never zero. [#ringStateValue] is the
    /// enforcer: it refuses a GLOBAL state with a `ringEpoch`.
    ///
    /// **Core KV holds no community ring state (C-L5B-5).** Community `c`'s `RingStateKey` is owned by its ring: it lives in governor
    /// `c`'s star-commit log (Wave 4, A-1), never core KV. [#ringStateValue] refuses every community ring, with or without an epoch, until
    /// Wave 4 adds the governor-side writer.
    ///
    /// **Two bypasses the writer must not use.** The codec does not re-check the ring clause on decode, and neither does the canonical
    /// constructor: the value does not carry its ring (the key does), so neither can know which clause applies. The one writer
    /// (`MembershipSlice`) builds every value through the factory with the ring of the key it writes, and a decoded value is one the
    /// factory built.
    ///
    /// No [VersionFenced] or [HolderFenced]: the writer commits it as a CAS on the committed value verbatim.
    record RingStateValue(Option<Long> ringEpoch, long lastDrainSeq, Option<RingFence> fence) implements AetherValue {
        static final Cause GLOBAL_RING_EPOCH_REFUSED = Causes.cause("The GLOBAL ring state carries no ringEpoch: GlobalRingAuthority is the one writer of GLOBAL ring epochs (C-L5B-3)");

        static final Cause COMMUNITY_RING_REFUSED = Causes.cause("Core KV holds no community ring state: community c's RingStateKey lives in governor c's star-commit log (C-L5B-5, Wave 4)");

        public static Result<RingStateValue> ringStateValue(RingId ringId,
                                                            Option<Long> ringEpoch,
                                                            long lastDrainSeq,
                                                            Option<RingFence> fence) {
            return switch (ringId) {
                case RingId.Global _ when ringEpoch.isPresent() -> GLOBAL_RING_EPOCH_REFUSED.result();
                case RingId.Community _ -> COMMUNITY_RING_REFUSED.result();
                case RingId.Global _ -> Result.success(new RingStateValue(ringEpoch, lastDrainSeq, fence));
            };
        }
    }

    /// The leader's quorum heartbeat (membership A-3, seams S4), stored under [AetherKey.QuorumHeartbeatKey]: the heartbeat
    /// `slot`, the committed `voters` it was issued over, and the `ballots` it carries. The leader writes `ballots = voters`
    /// (`PutHeartbeat(msgs, slot, voters, voters, FALSE)`): the value is applied only once a voter majority decided the commit.
    /// A node serves on an applied heartbeat whose slot advances and whose ballots are a majority of its voters
    /// (`QuorumServingRule`). Wave 1 writes it only from the unarmed membership step (lane L9): nothing produces the
    /// heartbeat tick until lane L7.
    ///
    /// No [VersionFenced] or [HolderFenced]: the writer commits it as a CAS on the committed value verbatim.
    record QuorumHeartbeatValue(long slot, Set<NodeId> voters, Set<NodeId> ballots) implements AetherValue {
        public QuorumHeartbeatValue {
            voters = Set.copyOf(voters);
            ballots = Set.copyOf(ballots);
        }

        public static QuorumHeartbeatValue quorumHeartbeatValue(long slot, Set<NodeId> voters, Set<NodeId> ballots) {
            return new QuorumHeartbeatValue(slot, voters, ballots);
        }
    }

    /// The operator's pause of one scheduled task, stored under [AetherKey.ScheduledTaskPauseKey]. Its
    /// presence is the pause; `pausedAt` records when, for the operator.
    record ScheduledTaskPauseValue(long pausedAt) implements AetherValue {
        public static ScheduledTaskPauseValue scheduledTaskPauseValue(long pausedAt) {
            return new ScheduledTaskPauseValue(pausedAt);
        }
    }

    /// The recorded state of a scheduled task (one row per task; per node for an ALL-mode task).
    ///
    /// `lastOutcome` is the outcome of the NEWEST fire whose outcome is recorded: [#OUTCOME_SUCCESS] (the callee completed
    /// it), [#OUTCOME_FAILURE] (a failure response, or the callee's node departed), [#OUTCOME_UNKNOWN] (a REMOTE fire
    /// whose response did not arrive within the invocation timeout: the callee may have run it, completed it or not;
    /// nothing here can say which), or empty (no fire recorded since the field exists). An UNKNOWN outcome is neither
    /// an execution nor a failure: it does not count in `totalExecutions` and does not move `consecutiveFailures`
    /// (the failure streak is neither reset nor extended). The task is "unknown" exactly while its newest fire's outcome
    /// is UNKNOWN ([#outcomeUnknown]): a later definite fire ends that, and so does the late answer of the newest fire.
    /// Nothing that must be done by a live process is part of that condition, so no node dying can leave it stuck.
    ///
    /// `completionTimeouts` and `lateResolutions` are MONOTONIC counters: every fire that timed out, and every timed-out
    /// fire whose response arrived late. Their difference approximates the fires whose outcome was never learned (it
    /// also holds the fires still waiting for their answer, and the answers a leader change lost): an estimate, not a
    /// gauge, deliberately: a gauge only a live process can lower sticks forever once that process is gone.
    ///
    /// `fireSeq` numbers the fires recorded in this row, newest highest, and never goes backwards; `newestFireAt` is when
    /// that newest fire started. A late resolution resolves ITS OWN fire (counts) but changes `lastOutcome` only if its
    /// fire is still the newest.
    ///
    /// `boundHolder` is the claim token of the SINGLE-mode fire this row was written for, none for a row written under no
    /// claim. It is not state: it is what the applier checks the write against ([HolderBound], [AetherKey.ScheduledTaskStateKey]).
    /// It was added under a NEW wire tag (2168): tag 1634 still decodes the previous shape ([LegacyScheduledTaskStateValue]) as a row with no
    /// bound holder.
    record ScheduledTaskStateValue(long lastExecutionAt,
                                   long nextFireAt,
                                   int consecutiveFailures,
                                   int totalExecutions,
                                   String lastFailureMessage,
                                   long updatedAt,
                                   int skippedOverlaps,
                                   String lastOutcome,
                                   int fireSeq,
                                   long newestFireAt,
                                   int completionTimeouts,
                                   int lateResolutions,
                                   Option<String> boundHolder) implements AetherValue, HolderBound {
        public static final String OUTCOME_SUCCESS = "SUCCESS";
        public static final String OUTCOME_FAILURE = "FAILURE";
        public static final String OUTCOME_UNKNOWN = "UNKNOWN";
        /// The row of a per-node (ALL-mode) task whose node left the cluster for good while its newest fire was unknown.
        public static final String OUTCOME_NODE_DEPARTED = "NODE_DEPARTED";

        /// A row written under no claim: the 12 components that predate `boundHolder`.
        public ScheduledTaskStateValue(long lastExecutionAt,
                                       long nextFireAt,
                                       int consecutiveFailures,
                                       int totalExecutions,
                                       String lastFailureMessage,
                                       long updatedAt,
                                       int skippedOverlaps,
                                       String lastOutcome,
                                       int fireSeq,
                                       long newestFireAt,
                                       int completionTimeouts,
                                       int lateResolutions) {
            this(lastExecutionAt,
                 nextFireAt,
                 consecutiveFailures,
                 totalExecutions,
                 lastFailureMessage,
                 updatedAt,
                 skippedOverlaps,
                 lastOutcome,
                 fireSeq,
                 newestFireAt,
                 completionTimeouts,
                 lateResolutions,
                 Option.none());
        }

        /// A row with no recorded outcome (the shape every row had before outcomes were recorded).
        public ScheduledTaskStateValue(long lastExecutionAt,
                                       long nextFireAt,
                                       int consecutiveFailures,
                                       int totalExecutions,
                                       String lastFailureMessage,
                                       long updatedAt,
                                       int skippedOverlaps) {
            this(lastExecutionAt,
                 nextFireAt,
                 consecutiveFailures,
                 totalExecutions,
                 lastFailureMessage,
                 updatedAt,
                 skippedOverlaps,
                 "",
                 0,
                 0,
                 0,
                 0);
        }

        /// This row as written on behalf of the SINGLE-mode fire that took the claim named by `holder` (see
        /// [ScheduledTaskClaimValue]): the applier refuses it once a newer acquisition is committed under the task's claim key,
        /// so a superseded fire's late write cannot overwrite the row of the fire that replaced it. A fire that holds no
        /// claim (ALL-mode, a manual inject) leaves the row unbound.
        public ScheduledTaskStateValue boundTo(Option<String> holder) {
            return new ScheduledTaskStateValue(lastExecutionAt,
                                               nextFireAt,
                                               consecutiveFailures,
                                               totalExecutions,
                                               lastFailureMessage,
                                               updatedAt,
                                               skippedOverlaps,
                                               lastOutcome,
                                               fireSeq,
                                               newestFireAt,
                                               completionTimeouts,
                                               lateResolutions,
                                               holder);
        }

        /// Whether the newest fire's outcome is unknown: the condition operators are told about.
        public boolean outcomeUnknown() {
            return OUTCOME_UNKNOWN.equals(lastOutcome);
        }

        /// The sequence number the next recorded fire of this row takes.
        public static int nextFireSeq(Option<ScheduledTaskStateValue> prior) {
            return prior.map(ScheduledTaskStateValue::fireSeq)
                        .or(0) + 1;
        }

        /// A fire (started at `firedAt`) that completed: an execution, the streak reset, the next fire sequence.
        public static ScheduledTaskStateValue successState(Option<ScheduledTaskStateValue> prior,
                                                           long nextFireAt,
                                                           long firedAt) {
            var now = System.currentTimeMillis();

            return new ScheduledTaskStateValue(now,
                                               nextFireAt,
                                               0,
                                               prior.map(ScheduledTaskStateValue::totalExecutions).or(0) + 1,
                                               "",
                                               now,
                                               prior.map(ScheduledTaskStateValue::skippedOverlaps).or(0),
                                               OUTCOME_SUCCESS,
                                               nextFireSeq(prior),
                                               firedAt,
                                               prior.map(ScheduledTaskStateValue::completionTimeouts).or(0),
                                               prior.map(ScheduledTaskStateValue::lateResolutions).or(0));
        }

        /// A fire (started at `firedAt`) that failed: the streak extended, not an execution, the next fire sequence.
        public static ScheduledTaskStateValue failureState(Option<ScheduledTaskStateValue> prior,
                                                           long nextFireAt,
                                                           long firedAt,
                                                           String failureMessage) {
            var now = System.currentTimeMillis();

            return new ScheduledTaskStateValue(now,
                                               nextFireAt,
                                               prior.map(ScheduledTaskStateValue::consecutiveFailures).or(0) + 1,
                                               prior.map(ScheduledTaskStateValue::totalExecutions).or(0),
                                               failureMessage,
                                               now,
                                               prior.map(ScheduledTaskStateValue::skippedOverlaps).or(0),
                                               OUTCOME_FAILURE,
                                               nextFireSeq(prior),
                                               firedAt,
                                               prior.map(ScheduledTaskStateValue::completionTimeouts).or(0),
                                               prior.map(ScheduledTaskStateValue::lateResolutions).or(0));
        }

        /// A REMOTE fire (started at `firedAt`) whose outcome is unknown (no response within the invocation timeout).
        /// Everything else carries over from `prior` unchanged: not an execution, not a failure, so `totalExecutions` and
        /// `consecutiveFailures` stay as they were; the outcome, the timeout total and the timestamps move.
        /// `lastFailureMessage` is left alone: it still describes the last real failure. The fire takes [#nextFireSeq].
        public static ScheduledTaskStateValue unknownOutcomeState(Option<ScheduledTaskStateValue> prior,
                                                                  long nextFireAt,
                                                                  long firedAt) {
            var now = System.currentTimeMillis();
            var seq = nextFireSeq(prior);

            return prior.map(p -> new ScheduledTaskStateValue(p.lastExecutionAt(),
                                                              nextFireAt,
                                                              p.consecutiveFailures(),
                                                              p.totalExecutions(),
                                                              p.lastFailureMessage(),
                                                              now,
                                                              p.skippedOverlaps(),
                                                              OUTCOME_UNKNOWN,
                                                              seq,
                                                              firedAt,
                                                              p.completionTimeouts() + 1,
                                                              p.lateResolutions()))
                        .or(new ScheduledTaskStateValue(0,
                                                        nextFireAt,
                                                        0,
                                                        0,
                                                        "",
                                                        now,
                                                        0,
                                                        OUTCOME_UNKNOWN,
                                                        seq,
                                                        firedAt,
                                                        1,
                                                        0));
        }

        /// The row a resolution is applied to: the newer, by `fireSeq`, of the committed `row` and `submitted`, the last row
        /// the resolving manager itself wrote (the submitted one on a tie: it carries every write since). The writer is
        /// asynchronous, so the committed row can lag what the manager has already decided: before the commit of this
        /// fire's own UNKNOWN, or of a NEWER fire's outcome. Applying the resolution to the lagging row would write the
        /// sequence BACKWARDS and, for an older fire's answer, overwrite the newer fire's outcome.
        public static ScheduledTaskStateValue resolutionBase(ScheduledTaskStateValue row,
                                                             ScheduledTaskStateValue submitted) {
            return row.fireSeq() > submitted.fireSeq()
                   ? row
                   : submitted;
        }

        /// The task was removed while its newest fire was unknown: the condition ends with the task, so a task registered
        /// again under the same key does not inherit it. Everything else, the sequence included, is kept.
        public static ScheduledTaskStateValue conditionClearedState(ScheduledTaskStateValue base) {
            return cleared(base, "");
        }

        /// The node that fired a per-node row left the cluster for good while its newest fire was unknown: nothing will
        /// ever write that row again, so the condition ends with the node ([#OUTCOME_NODE_DEPARTED]). Everything else is kept.
        public static ScheduledTaskStateValue nodeDepartedState(ScheduledTaskStateValue base) {
            return cleared(base, OUTCOME_NODE_DEPARTED);
        }

        private static ScheduledTaskStateValue cleared(ScheduledTaskStateValue base, String outcome) {
            return new ScheduledTaskStateValue(base.lastExecutionAt(),
                                               base.nextFireAt(),
                                               base.consecutiveFailures(),
                                               base.totalExecutions(),
                                               base.lastFailureMessage(),
                                               System.currentTimeMillis(),
                                               base.skippedOverlaps(),
                                               outcome,
                                               base.fireSeq(),
                                               base.newestFireAt(),
                                               base.completionTimeouts(),
                                               base.lateResolutions());
        }

        /// The fire numbered `fireSeq`, recorded as UNKNOWN, was answered LATE with success (#1723): it was an execution
        /// after all. It is counted in `totalExecutions` and `lateResolutions`. When it is still the NEWEST fire it also
        /// becomes the last outcome and resets the failure streak, as any success does; when a newer fire has been
        /// recorded since, that fire's outcome stands.
        public static ScheduledTaskStateValue lateSuccessState(ScheduledTaskStateValue base, int fireSeq) {
            var now = System.currentTimeMillis();
            var newest = base.fireSeq() == fireSeq;

            return new ScheduledTaskStateValue(newest
                                               ? now
                                               : base.lastExecutionAt(),
                                               base.nextFireAt(),
                                               newest
                                               ? 0
                                               : base.consecutiveFailures(),
                                               base.totalExecutions() + 1,
                                               base.lastFailureMessage(),
                                               now,
                                               base.skippedOverlaps(),
                                               newest
                                               ? OUTCOME_SUCCESS
                                               : base.lastOutcome(),
                                               base.fireSeq(),
                                               base.newestFireAt(),
                                               base.completionTimeouts(),
                                               base.lateResolutions() + 1);
        }

        /// The fire numbered `fireSeq`, recorded as UNKNOWN, was answered LATE with a failure (#1723): a failure after all.
        /// It is counted in `lateResolutions`. When it is still the NEWEST fire it also becomes the last outcome and
        /// extends the streak; when a newer fire has been recorded since, that fire's outcome and the streak stand.
        public static ScheduledTaskStateValue lateFailureState(ScheduledTaskStateValue base,
                                                               int fireSeq,
                                                               String failureMessage) {
            var now = System.currentTimeMillis();
            var newest = base.fireSeq() == fireSeq;

            return new ScheduledTaskStateValue(newest
                                               ? now
                                               : base.lastExecutionAt(),
                                               base.nextFireAt(),
                                               newest
                                               ? base.consecutiveFailures() + 1
                                               : base.consecutiveFailures(),
                                               base.totalExecutions(),
                                               newest
                                               ? failureMessage
                                               : base.lastFailureMessage(),
                                               now,
                                               base.skippedOverlaps(),
                                               newest
                                               ? OUTCOME_FAILURE
                                               : base.lastOutcome(),
                                               base.fireSeq(),
                                               base.newestFireAt(),
                                               base.completionTimeouts(),
                                               base.lateResolutions() + 1);
        }

        /// Records a skipped fixed-rate fire (previous invocation still in flight). Preserves every
        /// other field from `prior` untouched — only `updatedAt` (doubling as "last-skip timestamp")
        /// and `skippedOverlaps` advance. Absent prior state (first-ever fire skipped) starts from zero.
        public static ScheduledTaskStateValue skippedOverlapState(Option<ScheduledTaskStateValue> prior,
                                                                  long skippedAt) {
            return prior.map(p -> new ScheduledTaskStateValue(p.lastExecutionAt(),
                                                              p.nextFireAt(),
                                                              p.consecutiveFailures(),
                                                              p.totalExecutions(),
                                                              p.lastFailureMessage(),
                                                              skippedAt,
                                                              p.skippedOverlaps() + 1,
                                                              p.lastOutcome(),
                                                              p.fireSeq(),
                                                              p.newestFireAt(),
                                                              p.completionTimeouts(),
                                                              p.lateResolutions()))
                        .or(new ScheduledTaskStateValue(0, 0, 0, 0, "", skippedAt, 1));
        }
    }

    /// The durable in-flight claim of one SINGLE-mode scheduled task, stored under [AetherKey.ScheduledTaskClaimKey] (#1155).
    ///
    /// A fire is claimed before it runs and the claim is given up when the fire settles. `held` is true from the claim to
    /// the release; a released row stays (it is the chain the fence runs on) until its task is removed. `token` names ONE
    /// claim: a node that restarts, or is elected again, never owns the claim its predecessor took, whatever `holder` says.
    /// `term` is the leader epoch the claimant held and `claimedAt` its wall clock; both are for the operator and for the
    /// stale test, neither is compared for ownership.
    ///
    /// **Fence.** The row is [HolderFenced]. Every write is the immediate successor of the committed one, so of two writers
    /// that read the same row, one commits and the other is refused by the applier. A release is also the holder's own:
    /// the applier applies it only over a row carrying the releaser's `token`. The version alone would not do, because a
    /// chain restarts at 1 when the row is removed with its task and written again: an old fire's release can then be the
    /// immediate successor of a new holder's row. A leader that overrides a stale claim writes the successor, and the old
    /// holder's release is refused either way. The only write not gated on the token is the takeover itself (it displaces
    /// the holder, by design, and staleness reads a wall clock the applier must not). A refused write mutates nothing and
    /// emits no notification, so each writer confirms by re-reading the committed row ([VersionFenced]'s own protocol).
    ///
    /// **Stale test.** A held claim is stale once `now - claimedAt` reaches the caller's bound ([#isStale]); the bound is the
    /// caller's, because the claim cannot know the task's interval. The comparison mixes the claimant's clock with the
    /// evaluator's: clock skew between nodes moves the moment a claim reads as stale by the skew, nothing more.
    record ScheduledTaskClaimValue(NodeId holder, long term, String token, long claimedAt, boolean held, long version) implements AetherValue, HolderFenced {
        /// A new claim over `prior` (a released claim, a stale one, or none): the immediate successor of `prior`.
        public static ScheduledTaskClaimValue claimed(Option<ScheduledTaskClaimValue> prior,
                                                      NodeId holder,
                                                      long term,
                                                      String token,
                                                      long now) {
            return new ScheduledTaskClaimValue(holder, term, token, now, true, nextVersion(prior));
        }

        /// The version a write over `prior` takes: the first write is 1, every later one the successor.
        public static long nextVersion(Option<ScheduledTaskClaimValue> prior) {
            return prior.map(ScheduledTaskClaimValue::version)
                        .or(0L) + 1;
        }

        @Override
        public long fenceVersion() {
            return version;
        }

        @Override
        public String fenceHolder() {
            return token;
        }

        @Override
        public boolean fenceReleases() {
            return ! held;
        }

        /// This claim given up: the immediate successor, the same claimant, no longer held.
        public ScheduledTaskClaimValue released() {
            return new ScheduledTaskClaimValue(holder, term, token, claimedAt, false, version + 1);
        }

        /// Whether this row is the claim named by `claimToken`, held.
        public boolean heldBy(String claimToken) {
            return held && token.equals(claimToken);
        }

        /// Whether this row is the claim named by `claimToken`, given up.
        public boolean releasedBy(String claimToken) {
            return ! held && token.equals(claimToken);
        }

        /// Whether a held claim is older than `staleAfterMillis` at `now`: its holder has not given it up in that time and
        /// is taken to be gone. A released claim is never stale, it is free.
        public boolean isStale(long now, long staleAfterMillis) {
            return held && now - claimedAt >= staleAfterMillis;
        }
    }

    record VersionRoutingValue(Version oldVersion, Version newVersion, int newWeight, int oldWeight, long updatedAt) implements AetherValue {
        public static VersionRoutingValue versionRoutingValue(Version oldVersion, Version newVersion) {
            return new VersionRoutingValue(oldVersion, newVersion, 0, 1, System.currentTimeMillis());
        }

        public static VersionRoutingValue versionRoutingValueAllNew(Version oldVersion, Version newVersion) {
            return new VersionRoutingValue(oldVersion, newVersion, 1, 0, System.currentTimeMillis());
        }

        public VersionRoutingValue withRouting(int newWeight, int oldWeight) {
            return new VersionRoutingValue(oldVersion, newVersion, newWeight, oldWeight, System.currentTimeMillis());
        }

        public boolean isAllNew() {
            return oldWeight == 0;
        }

        public boolean isAllOld() {
            return newWeight == 0;
        }
    }

    /// The stages of a canary are two lists of equal length, one entry per stage: the share of traffic on the new version in percent, and
    /// the observation time in minutes. Both are empty for the other strategies.
    record DeploymentValue(String deploymentId,
                           String blueprintId,
                           String oldVersion,
                           String newVersion,
                           String strategy,
                           String state,
                           String routing,
                           List<Integer> canaryStagePercents,
                           List<Integer> canaryStageMinutes,
                           String thresholds,
                           String cleanupPolicy,
                           String artifacts,
                           int newInstances,
                           long createdAt,
                           long updatedAt) implements AetherValue {
        public DeploymentValue {
            canaryStagePercents = List.copyOf(canaryStagePercents);
            canaryStageMinutes = List.copyOf(canaryStageMinutes);
        }

        /// The same record in another state. Every other field keeps its stored value, readable or not.
        public DeploymentValue withState(String newState, long newUpdatedAt) {
            return new DeploymentValue(deploymentId,
                                       blueprintId,
                                       oldVersion,
                                       newVersion,
                                       strategy,
                                       newState,
                                       routing,
                                       canaryStagePercents,
                                       canaryStageMinutes,
                                       thresholds,
                                       cleanupPolicy,
                                       artifacts,
                                       newInstances,
                                       createdAt,
                                       newUpdatedAt);
        }

        public static DeploymentValue deploymentValue(String deploymentId,
                                                      String blueprintId,
                                                      String oldVersion,
                                                      String newVersion,
                                                      String strategy,
                                                      String state,
                                                      String routing,
                                                      List<Integer> canaryStagePercents,
                                                      List<Integer> canaryStageMinutes,
                                                      String thresholds,
                                                      String cleanupPolicy,
                                                      String artifacts,
                                                      int newInstances,
                                                      long createdAt,
                                                      long updatedAt) {
            return new DeploymentValue(deploymentId,
                                       blueprintId,
                                       oldVersion,
                                       newVersion,
                                       strategy,
                                       state,
                                       routing,
                                       canaryStagePercents,
                                       canaryStageMinutes,
                                       thresholds,
                                       cleanupPolicy,
                                       artifacts,
                                       newInstances,
                                       createdAt,
                                       updatedAt);
        }
    }

    /// Rollback bookkeeping for one artifact base. `updatedAt` is when `currentVersion` became the target —
    /// the anchor of the auto-rollback bake window (#1573). `rollbackCount`, `lastRollbackAt` and
    /// `failedVersions` are committed in the SAME batch as the rollback's SliceTarget put, so cooldown,
    /// maxRollbacks and the never-roll-back-to-a-failed-version rule survive a leader change.
    record PreviousVersionValue(ArtifactBase artifactBase,
                                Version previousVersion,
                                Version currentVersion,
                                long updatedAt,
                                int rollbackCount,
                                long lastRollbackAt,
                                List<Version> failedVersions) implements AetherValue {
        public PreviousVersionValue {
            failedVersions = List.copyOf(failedVersions);
        }

        public static PreviousVersionValue previousVersionValue(ArtifactBase artifactBase,
                                                                Version previousVersion,
                                                                Version currentVersion) {
            return new PreviousVersionValue(artifactBase,
                                            previousVersion,
                                            currentVersion,
                                            System.currentTimeMillis(),
                                            0,
                                            0,
                                            List.of());
        }

        /// A new target version was deployed: the rollback history carries over.
        public PreviousVersionValue withVersionChange(Version newVersion, long nowMs) {
            return withVersionChange(currentVersion, newVersion, nowMs);
        }

        /// A new target version was deployed over `previous`, which need not be this record's own current version
        /// (#2613: the previous version is the one the SliceTarget change replaced). The rollback history carries over.
        public PreviousVersionValue withVersionChange(Version previous, Version newVersion, long nowMs) {
            return new PreviousVersionValue(artifactBase,
                                            previous,
                                            newVersion,
                                            nowMs,
                                            rollbackCount,
                                            lastRollbackAt,
                                            failedVersions);
        }

        /// An automatic rollback from `failedVersion` to `target` committed at `nowMs`.
        public PreviousVersionValue withRollback(Version failedVersion, Version target, long nowMs) {
            var failed = new ArrayList<>(failedVersions);

            if (!failed.contains(failedVersion)) {
                failed.add(failedVersion);
            }

            return new PreviousVersionValue(artifactBase, failedVersion, target, nowMs, rollbackCount + 1, nowMs, failed);
        }

        /// Operator reset of the rollback budget; the failed-version record is kept.
        public PreviousVersionValue withRollbackCountReset() {
            return new PreviousVersionValue(artifactBase,
                                            previousVersion,
                                            currentVersion,
                                            updatedAt,
                                            0,
                                            0,
                                            failedVersions);
        }
    }

    record HttpNodeRouteValue(String artifactCoord, String sliceMethod, String state, int weight, long registeredAt) implements AetherValue {
        public static HttpNodeRouteValue httpNodeRouteValue(String artifactCoord, String sliceMethod) {
            return new HttpNodeRouteValue(artifactCoord, sliceMethod, "ACTIVE", 100, System.currentTimeMillis());
        }

        public static HttpNodeRouteValue httpNodeRouteValue(String artifactCoord,
                                                            String sliceMethod,
                                                            String state,
                                                            int weight) {
            return new HttpNodeRouteValue(artifactCoord, sliceMethod, state, weight, System.currentTimeMillis());
        }

        public HttpNodeRouteValue withState(String newState) {
            return new HttpNodeRouteValue(artifactCoord, sliceMethod, newState, weight, registeredAt);
        }

        public HttpNodeRouteValue withWeight(int newWeight) {
            return new HttpNodeRouteValue(artifactCoord, sliceMethod, state, newWeight, registeredAt);
        }

        public boolean isRoutable() {
            return "ACTIVE".equals(state) && weight > 0;
        }
    }

    record AlertThresholdValue(String metricName, double warningThreshold, double criticalThreshold, long updatedAt) implements AetherValue {
        public static AlertThresholdValue alertThresholdValue(String metricName, double warning, double critical) {
            return new AlertThresholdValue(metricName, warning, critical, System.currentTimeMillis());
        }

        public AlertThresholdValue withThresholds(double warning, double critical) {
            return new AlertThresholdValue(metricName, warning, critical, System.currentTimeMillis());
        }
    }

    record LogLevelValue(String loggerName, String level, long updatedAt) implements AetherValue {
        public static LogLevelValue logLevelValue(String loggerName, String level) {
            return new LogLevelValue(loggerName, level, System.currentTimeMillis());
        }
    }

    record ObservabilityConfigValue(String artifactBase,
                                    String methodName,
                                    boolean logging,
                                    boolean metrics,
                                    boolean spans,
                                    boolean tracing,
                                    int depth,
                                    long updatedAt) implements AetherValue {
        public static ObservabilityConfigValue observabilityConfigValue(String artifactBase,
                                                                        String methodName,
                                                                        boolean logging,
                                                                        boolean metrics,
                                                                        boolean spans,
                                                                        boolean tracing,
                                                                        int depth) {
            return new ObservabilityConfigValue(artifactBase,
                                                methodName,
                                                logging,
                                                metrics,
                                                spans,
                                                tracing,
                                                depth,
                                                System.currentTimeMillis());
        }
    }

    record ConfigValue(String key, String value, long updatedAt) implements AetherValue {
        public static ConfigValue configValue(String key, String value) {
            return new ConfigValue(key, value, System.currentTimeMillis());
        }

        /// Names the key in its printed form ([PrintedKey]) and leaves the value out; the components keep both.
        @Override
        public String toString() {
            return "ConfigValue[key=" + PrintedKey.printedKey(key) + ", updatedAt=" + updatedAt + "]";
        }
    }

    /// Worker/core activation directive (worker-membership-spec §4 line 79): the leader-authored,
    /// node-keyed role assignment. Extended additively with `communityId` + `governorHint` so a
    /// WORKER directive carries its community assignment and a governor address hint through the
    /// already-canonical directive path — community assignment happens at the same moment as role
    /// assignment. Both are empty for a CORE directive (and for a community-less WORKER).
    ///
    /// Optional-field idiom mirrors [DhtPartitionOwnershipValue.ownerCommunityId]: empty-string is
    /// the canonical "absent" form, normalized in the compact constructor so a `null` from a
    /// wire/codec edge collapses to `""` (preserving `equals` with the role-only constructors).
    record ActivationDirectiveValue(String role, String communityId, String governorHint) implements AetherValue, CommunityFenced {
        public static final String CORE = "CORE";
        public static final String WORKER = "WORKER";

        public ActivationDirectiveValue {
            if (communityId == null) {
                communityId = "";
            }

            if (governorHint == null) {
                governorHint = "";
            }
        }

        /// Backward-compatible role-only constructor — pre-existing call sites pass a bare role;
        /// `communityId`/`governorHint` default empty (CORE or community-less WORKER semantics).
        public ActivationDirectiveValue(String role) {
            this(role, "", "");
        }

        /// H11 (#1840): the committed non-empty community of a NodeId is final; see [CommunityFenced].
        /// A CORE directive carries no community, so it fences nothing.
        @Override
        public String fenceCommunity() {
            return communityId;
        }

        public static ActivationDirectiveValue core() {
            return new ActivationDirectiveValue(CORE, "", "");
        }

        public static ActivationDirectiveValue worker() {
            return new ActivationDirectiveValue(WORKER, "", "");
        }

        /// Community-assigned WORKER directive — carries the committed `communityId` and a governor
        /// address hint alongside the WORKER role (§4 line 79).
        public static ActivationDirectiveValue worker(String communityId, String governorHint) {
            return new ActivationDirectiveValue(WORKER, communityId, governorHint);
        }
    }

    /// `currentKeyId` is the lost-update fence (RFC-0018, #570), added for #683 alongside the
    /// producer: the rotation route reads the committed record and writes `prior + 1`, so two
    /// concurrent ADMIN rotations — or one CLI retry after a client-side timeout, realistic on the
    /// emergency path this route exists for — both derive the same successor id from the same base.
    /// Without the fence consensus orders them and the cluster converges, but during the window a
    /// peer holding key A under id N+1 receives a datagram encrypted with key B under the SAME id:
    /// `resolveKey` SUCCEEDS and GCM tag verification then fails, so the failure surfaces as a
    /// decryption error rather than an unknown-key miss. [VersionFenced] makes the second writer a
    /// refused write instead, and the route confirms by re-reading the committed record.
    record GossipKeyRotationValue(int currentKeyId,
                                  String currentKey,
                                  int previousKeyId,
                                  String previousKey,
                                  long rotatedAt) implements AetherValue, VersionFenced {
        /// Names the key ids, not the keys.
        @Override
        public String toString() {
            return "GossipKeyRotationValue[currentKeyId=" + currentKeyId
                 + ", previousKeyId=" + previousKeyId
                 + ", rotatedAt=" + rotatedAt
                 + "]";
        }

        @Override
        public long fenceVersion() {
            return currentKeyId;
        }

        public static GossipKeyRotationValue gossipKeyRotationValue(int currentKeyId, String currentKey) {
            return new GossipKeyRotationValue(currentKeyId, currentKey, 0, "", System.currentTimeMillis());
        }

        public static GossipKeyRotationValue gossipKeyRotationValue(int currentKeyId,
                                                                    String currentKey,
                                                                    int previousKeyId,
                                                                    String previousKey) {
            return new GossipKeyRotationValue(currentKeyId,
                                              currentKey,
                                              previousKeyId,
                                              previousKey,
                                              System.currentTimeMillis());
        }

        public boolean hasPreviousKey() {
            return ! previousKey.isEmpty();
        }
    }

    record GovernorAnnouncementValue(NodeId governorId,
                                     int memberCount,
                                     List<NodeId> members,
                                     String tcpAddress,
                                     long announcedAt,
                                     long communityTerm,
                                     Epoch communityEpoch,
                                     Epoch observedCoreEpoch,
                                     HlcTimestamp transitionedAt,
                                     boolean dissolved) implements AetherValue, OwnerFenced<Epoch, NodeId>, LeaderAuthorized {
        @Override
        public NodeId fenceOwner() {
            return governorId;
        }

        /// Ownership fence (#345 piece 1a): the governor's `communityEpoch` is the fencing token, so
        /// the Rabia applier rejects a deposed governor's strictly-older-epoch announcement. Same-epoch
        /// re-writes (reannounce / dissolve) require the same governor identity.
        /// Only `withGovernorChange` bumps the epoch.
        @Override
        public Epoch fenceEpoch() {
            return communityEpoch;
        }

        public GovernorAnnouncementValue {
            members = members == null
                      ? List.of()
                      : List.copyOf(members);
            if (tcpAddress == null) {
                tcpAddress = "";
            }

            if (communityEpoch == null) {
                communityEpoch = Epoch.ZERO;
            }

            if (observedCoreEpoch == null) {
                observedCoreEpoch = Epoch.ZERO;
            }

            if (transitionedAt == null) {
                transitionedAt = HlcTimestamp.ZERO;
            }
        }

        public static GovernorAnnouncementValue governorAnnouncementValue(NodeId governorId, int memberCount) {
            return new GovernorAnnouncementValue(governorId,
                                                 memberCount,
                                                 List.of(),
                                                 "",
                                                 System.currentTimeMillis(),
                                                 0L,
                                                 Epoch.ZERO,
                                                 Epoch.ZERO,
                                                 HlcTimestamp.ZERO,
                                                 false);
        }

        public static GovernorAnnouncementValue governorAnnouncementValue(NodeId governorId,
                                                                          int memberCount,
                                                                          long announcedAt) {
            return new GovernorAnnouncementValue(governorId,
                                                 memberCount,
                                                 List.of(),
                                                 "",
                                                 announcedAt,
                                                 0L,
                                                 Epoch.ZERO,
                                                 Epoch.ZERO,
                                                 HlcTimestamp.ZERO,
                                                 false);
        }

        public static GovernorAnnouncementValue governorAnnouncementValue(NodeId governorId,
                                                                          List<NodeId> members,
                                                                          String tcpAddress) {
            return new GovernorAnnouncementValue(governorId,
                                                 members.size(),
                                                 List.copyOf(members),
                                                 tcpAddress,
                                                 System.currentTimeMillis(),
                                                 0L,
                                                 Epoch.ZERO,
                                                 Epoch.ZERO,
                                                 HlcTimestamp.ZERO,
                                                 false);
        }

        public static GovernorAnnouncementValue governorAnnouncementValue(NodeId governorId,
                                                                          int memberCount,
                                                                          List<NodeId> members,
                                                                          String tcpAddress,
                                                                          long announcedAt) {
            return new GovernorAnnouncementValue(governorId,
                                                 memberCount,
                                                 members,
                                                 tcpAddress,
                                                 announcedAt,
                                                 0L,
                                                 Epoch.ZERO,
                                                 Epoch.ZERO,
                                                 HlcTimestamp.ZERO,
                                                 false);
        }

        public static GovernorAnnouncementValue governorAnnouncementValue(NodeId governorId,
                                                                          List<NodeId> members,
                                                                          String tcpAddress,
                                                                          long announcedAt,
                                                                          long communityTerm,
                                                                          Epoch communityEpoch,
                                                                          Epoch observedCoreEpoch,
                                                                          HlcTimestamp transitionedAt,
                                                                          boolean dissolved) {
            return new GovernorAnnouncementValue(governorId,
                                                 members.size(),
                                                 members,
                                                 tcpAddress,
                                                 announcedAt,
                                                 communityTerm,
                                                 communityEpoch,
                                                 observedCoreEpoch,
                                                 transitionedAt,
                                                 dissolved);
        }

        public GovernorAnnouncementValue withMemberCount(int newCount) {
            return new GovernorAnnouncementValue(governorId,
                                                 newCount,
                                                 members,
                                                 tcpAddress,
                                                 System.currentTimeMillis(),
                                                 communityTerm,
                                                 communityEpoch,
                                                 observedCoreEpoch,
                                                 transitionedAt,
                                                 dissolved);
        }

        /// True when `other` differs from this value in the two time stamps alone, i.e. committing this value over
        /// `other` would change nothing but when it was announced: `announcedAt`, and `observedCoreEpoch`, which is the
        /// core's generation counter at that moment (it ticks once a second while the core leads) and which nothing
        /// reads from an announcement. Both are refreshed by the governor's timer.
        public boolean unchangedFrom(GovernorAnnouncementValue other) {
            return new GovernorAnnouncementValue(governorId,
                                                 memberCount,
                                                 members,
                                                 tcpAddress,
                                                 other.announcedAt(),
                                                 communityTerm,
                                                 communityEpoch,
                                                 other.observedCoreEpoch(),
                                                 transitionedAt,
                                                 dissolved).equals(other);
        }

        public GovernorAnnouncementValue withMembers(List<NodeId> newMembers, String newTcpAddress, Epoch coreEpoch) {
            return new GovernorAnnouncementValue(governorId,
                                                 newMembers.size(),
                                                 List.copyOf(newMembers),
                                                 newTcpAddress,
                                                 System.currentTimeMillis(),
                                                 communityTerm,
                                                 communityEpoch,
                                                 coreEpoch,
                                                 transitionedAt,
                                                 dissolved);
        }

        public GovernorAnnouncementValue withGovernorChange(NodeId newGovernor,
                                                            List<NodeId> newMembers,
                                                            String newTcpAddress,
                                                            Epoch newObservedCoreEpoch,
                                                            HlcTimestamp newTransitionedAt) {
            var nextTerm = communityTerm + 1;

            return new GovernorAnnouncementValue(newGovernor,
                                                 newMembers.size(),
                                                 List.copyOf(newMembers),
                                                 newTcpAddress,
                                                 System.currentTimeMillis(),
                                                 nextTerm,
                                                 Epoch.epoch(communityEpoch.incarnation(), nextTerm, 0L),
                                                 newObservedCoreEpoch,
                                                 newTransitionedAt,
                                                 false);
        }

        public GovernorAnnouncementValue withDissolved() {
            return new GovernorAnnouncementValue(governorId,
                                                 memberCount,
                                                 members,
                                                 tcpAddress,
                                                 System.currentTimeMillis(),
                                                 communityTerm,
                                                 communityEpoch,
                                                 observedCoreEpoch,
                                                 transitionedAt,
                                                 true);
        }
    }

    /// Three-phase model (D.3, 2026-05-11):
    /// - `COLD_BOOT` — cluster never had quorum. SWIM suppresses `FaultyObserved` for
    ///   never-healthy peers (preserves the cold-boot-during-formation invariant).
    ///   MembershipFsm structural bootstrap-safety suppresses STOPPED/DRAINING writes.
    ///   CTM auto-heal is suspended. Transition out: first time the cluster reaches a
    ///   quorum of present peers AND a leader is elected, sustained for `stableWindowMs`.
    /// - `NORMAL` — full failure semantics. No suppression anywhere.
    /// - `RECOVERING` — cluster previously reached NORMAL but lost quorum (e.g.,
    ///   compose-restart, network partition, sustained chaos). SWIM emits FaultyObserved
    ///   with NORMAL semantics — `everSeenHealthy` gate is bypassed because the peer was
    ///   visible-and-healthy in the prior NORMAL period. the leader FSM writes lifecycle
    ///   transitions normally. CTM auto-heal stays suspended (operator-free recovery is
    ///   the goal; provisioning resumes only after stability). Transition back to NORMAL:
    ///   quorum-stable for `recoveryStableWindowMs`.
    @Codec
    enum ClusterPhase {
        COLD_BOOT,
        NORMAL,
        RECOVERING,
        /// Wire sentinel (#964): an ordinal this node cannot name decodes here instead of throwing.
        /// Never NORMAL, so the topology action gated on NORMAL stays closed.
        /// Must stay LAST -- a new constant appended after it, or inserted before it, is read as
        /// UNKNOWN by an older node either way.
        UNKNOWN
    }

    /// The deployment engine a cluster runs (phase-3 design 8.2). `FSM2` is the default of every node; `LEGACY` is the engine it replaces (removed in F7).
    @Codec
    enum DeploymentEngine {
        LEGACY,
        FSM2,
        /// Wire sentinel required of every `@Codec` enum; not an engine a leader mints.
        UNKNOWN
    }

    /// The engine marker, under [AetherKey.DeploymentEngineKey] (phase-3 design 8.2, H-5): `engine` is the engine the minting leader was
    /// configured with, `mintedBy` and `mintedAt` name that leader (the committed `LeaderValue` at refusal time may name a later one, so a
    /// refusal reads the writer from here). [LeaderAuthorized]: the only writer is the lineage mint's `LeaderTransaction`, which expects the
    /// incarnation key and this key both absent, so either both commit or neither does.
    record DeploymentEngineValue(DeploymentEngine engine, NodeId mintedBy, long mintedAt) implements AetherValue, LeaderAuthorized {}

    /// #3413: the ONE drain ledger of the cluster, under [AetherKey.DrainLedgerKey]. `queue` is the open drains in drain order (the head is
    /// `queue.getFirst()`); `ends` records the entries that left it, and nothing else. The refusal facts are values of their own, independent
    /// of any entry and of `ends` (#3413 G44): `endedAttempts` (G40) holds every attempt an END named while no entry carried it, so a late ACCEPT of
    /// that attempt is refused, and `deadLives` holds the highest dead life of a node, so an ACCEPT of that life or an earlier one is refused.
    /// The two are bounded (#3413 G44.1, G44.1a): `deadLives` only grows and is NEVER dropped (one per target, so its size is bounded by the node
    /// identities ever admitted; no fact removes an identity), and an `endedAttempts` marker carries the life its ACCEPT named and leaves in the step
    /// that raises the target's dead life to that life or above, because that dead life refuses everything the marker refused. A `List`, never a map: the order is part of the value and travels in its
    /// encoding. [LeaderAuthorized]: a bare `Put` over a committed ledger is dropped and a bare `Remove` refused, so only a leader transaction
    /// writes it (the key's own marker closes the same gap while no ledger exists).
    ///
    /// INV-L2, enforced by the compact constructor so that no writer and no decoding replica can hold a ledger that breaks it: a target is named
    /// at most once in `queue`, at most once in `ends`, at most once in `deadLives`, an attempt (target, acceptId) at most once in `endedAttempts`, and only the head may be `started`. The constructor throws on a violation (a construction
    /// invariant of a value type, ruled in the #3413 design): the one transition function checks before it constructs, so it never triggers it.
    record DrainLedger(List<OpenDrain> queue,
                       List<DrainEnd> ends,
                       List<EndedAttempt> endedAttempts,
                       List<DeadLife> deadLives) implements AetherValue, LeaderAuthorized, TransitionFenced {
        @SuppressWarnings("JBCT-EX-01") public DrainLedger {
            queue = List.copyOf(queue);
            ends = List.copyOf(ends);
            endedAttempts = List.copyOf(endedAttempts);
            deadLives = List.copyOf(deadLives);
            requireAtMostOnce(queue.stream().map(OpenDrain::target).toList(),
                              "queue");
            requireAtMostOnce(ends.stream().map(DrainEnd::target).toList(),
                              "ends");
            requireAtMostOnce(endedAttempts.stream().map(marker -> List.of(marker.target(), marker.acceptId())).toList(),
                              "endedAttempts");
            requireAtMostOnce(deadLives.stream().map(DeadLife::target).toList(),
                              "deadLives");
            if (queue.stream().skip(1).anyMatch(OpenDrain::started)) {
                throw new IllegalArgumentException("only the head of the drain queue may be started");
            }
        }

        /// A ledger that carries no refusal fact (no ended attempt, no dead life).
        public static DrainLedger drainLedger(List<OpenDrain> queue, List<DrainEnd> ends) {
            return new DrainLedger(queue, ends, List.of(), List.of());
        }

        /// A ledger that carries no dead life.
        public static DrainLedger drainLedger(List<OpenDrain> queue,
                                              List<DrainEnd> ends,
                                              List<EndedAttempt> endedAttempts) {
            return new DrainLedger(queue, ends, endedAttempts, List.of());
        }

        public static DrainLedger drainLedger(List<OpenDrain> queue,
                                              List<DrainEnd> ends,
                                              List<EndedAttempt> endedAttempts,
                                              List<DeadLife> deadLives) {
            return new DrainLedger(queue, ends, endedAttempts, deadLives);
        }

        public static Result<DrainLedgerTransitions.Transition> apply(Option<DrainLedger> expected,
                                                                      DrainLedgerTransitions.Input input) {
            return DrainLedgerTransitions.apply(expected, input);
        }

        /// #3413 P5c, G36: the ledger a first write steps from.
        private static final DrainLedger EMPTY = new DrainLedger(List.of(), List.of(), List.of(), List.of());

        /// #3413 P5c, G36: [#admits] over the committed ledger, or over the empty one when none is committed. A committed value of another
        /// type cannot sit under the ledger's key (the key is typed to it), so it is read as no ledger.
        @Override
        public boolean admitsFrom(Option<Object> committed) {
            return admits(committed.filter(DrainLedger.class::isInstance).map(DrainLedger.class::cast).or(EMPTY));
        }

        /// The one reason a restore never installs a ledger by its state; see [#restoreRefusal].
        static final Cause NOT_BACKED_UP = Causes.cause("The drain ledger is not part of a backup");

        /// Always refused: the ledger is runtime state of the running cluster and no backup carries it, so no backed-up ledger exists to judge. Its
        /// first-write rule ([#admitsFrom] of none) still holds under a restore.
        @Override
        public Option<Cause> restoreRefusal() {
            return Option.some(NOT_BACKED_UP);
        }

        /// #3413 P5c, G36: the ONE admission function. This ledger N is a legal step from `previous` P (the empty ledger for a first write) iff
        /// (1) every entry of P, by identity (target, acceptId, life), either stays in N's queue without losing `started`, or has left and has a
        /// new end naming that identity (INV-L2 admits at most one per target) whose (started, cause, authorized) is a row of [DrainEndTable#ADMISSIBLE]; (2) no end of P is
        /// removed or changed, except that a target's new end replaces its earlier one (INV-L2 allows one end per target); (3) every new end
        /// closes an entry of P that has left and names a life at or above that entry's (G41.1: an end, a terminal fact included, is about ONE life
        /// of the node, (target, incarnation), and ends only an entry opened against that life or an earlier one). A first write therefore carries no ends. (4) (G40) the ended-attempt markers added by the step name
        /// no entry of P; (5) (G44, G44.1, G44.1a) a refusal fact leaves only when a fact that stays refuses everything it refused: every dead life of P is
        /// in N or raised (the highest dead life of a node, independent of any entry and of `ends`, never dropped), and every ended attempt of P is in N or
        /// subsumed by N's dead life of its target (`life` at or below it); (6) (G44) every entry of N is admissible against N's own
        /// refusal facts ([#admitsEntry]: its life above the node's highest dead life, its attempt not ended), which judges every ACCEPT and every entry write
        /// by the same two predicates the ACCEPT's refusal reads; and a step that adds a marker leaves `ends` untouched, so the marker is never an end.
        public boolean admits(DrainLedger previous) {
            var added = ends.stream().filter(end -> !previous.ends.contains(end)).toList();
            var marked = endedAttempts.stream().filter(marker -> !previous.endedAttempts.contains(marker)).toList();

            return previous.queue.stream()
                                 .allMatch(entry -> stepsLegally(entry, added))
                   && previous.ends.stream()
                                   .allMatch(end -> keepsOrReplaces(end, added))
                   && added.stream()
                           .allMatch(end -> closesLeaver(end, previous))
                   && marked.stream()
                            .allMatch(marker -> namesNoEntry(marker, previous))
                   && previous.endedAttempts.stream()
                                            .allMatch(this::keepsOrSubsumes)
                   && previous.deadLives.stream()
                                        .allMatch(this::keepsOrRaises)
                   && queue.stream()
                           .allMatch(this::admitsEntry)
                   && (marked.isEmpty() || ends.equals(previous.ends));
        }

        /// #3413 G44: an ACCEPT for `life` of `target` is refused TargetGone iff the node's highest dead life is at or above it (the life 0 is the unknown
        /// one, at or below every dead life).
        public boolean deadAt(NodeId target, long life) {
            return deadLives.stream()
                            .anyMatch(dead -> dead.target()
                                                  .equals(target) && life <= dead.incarnation());
        }

        /// #3413 G44: an ACCEPT of attempt `acceptId` for `target` is refused AttemptEnded iff an END named that attempt while no entry carried it.
        public boolean endedAttempt(NodeId target, AcceptId acceptId) {
            return endedAttempts.stream()
                                .anyMatch(marker -> marker.target()
                                                          .equals(target) && marker.acceptId()
                                                                                   .equals(acceptId));
        }

        /// #3413 G44: an entry stands against the refusal facts of this ledger iff its life is above its node's highest dead life and its attempt
        /// was not ended.
        private boolean admitsEntry(OpenDrain entry) {
            return ! deadAt(entry.target(), entry.incarnation()) && !endedAttempt(entry.target(), entry.acceptId());
        }

        /// #3413 G44.1: an ended attempt of P stays in N, or N's dead life of its target is at or above the life the attempt's ACCEPT named
        /// (that dead life refuses every ACCEPT the marker refused, so the marker may leave).
        private boolean keepsOrSubsumes(EndedAttempt marker) {
            return endedAttempts.contains(marker) || deadAt(marker.target(), marker.life());
        }

        private boolean keepsOrRaises(DeadLife dead) {
            return deadLives.stream()
                            .anyMatch(held -> held.target()
                                                  .equals(dead.target()) && held.incarnation() >= dead.incarnation());
        }

        private static boolean namesNoEntry(EndedAttempt marker, DrainLedger previous) {
            return ! carries(previous.queue, marker);
        }

        private static boolean carries(List<OpenDrain> entries, EndedAttempt marker) {
            return entries.stream()
                          .anyMatch(entry -> entry.target()
                                                  .equals(marker.target()) && entry.acceptId()
                                                                                   .equals(marker.acceptId()));
        }

        private boolean stepsLegally(OpenDrain entry, List<DrainEnd> added) {
            return holds(entry)
                   ? !unstarts(entry)
                   : endedLegally(entry, added);
        }

        private boolean holds(OpenDrain entry) {
            return queue.stream()
                        .anyMatch(held -> sameEntry(held, entry));
        }

        private boolean unstarts(OpenDrain entry) {
            return entry.started()
                   && queue.stream()
                           .anyMatch(held -> sameEntry(held, entry) && !held.started());
        }

        private static boolean endedLegally(OpenDrain entry, List<DrainEnd> added) {
            return added.stream()
                        .anyMatch(end -> names(end, entry) && DrainEndTable.ADMISSIBLE.contains(DrainEndTable.Step.step(entry.started(),
                                                                                                                        end.cause(),
                                                                                                                        end.authorized())));
        }

        private boolean keepsOrReplaces(DrainEnd end, List<DrainEnd> added) {
            return ends.contains(end) || added.stream()
                                              .anyMatch(next -> next.target()
                                                                    .equals(end.target()));
        }

        private boolean closesLeaver(DrainEnd end, DrainLedger previous) {
            return previous.queue.stream()
                                 .anyMatch(entry -> names(end, entry)
                                                    && !holds(entry)
                                                    && end.incarnation() >= entry.incarnation());
        }

        /// An entry's identity is (target, acceptId, life) (G41.1: one key, (node, life), for every drain record): a life rewritten under the same
        /// attempt is another entry, so it has to be ended and opened, each judged.
        private static boolean sameEntry(OpenDrain left, OpenDrain right) {
            return left.target()
                       .equals(right.target())
                   && left.acceptId()
                          .equals(right.acceptId())
                   && left.incarnation() == right.incarnation();
        }

        private static boolean names(DrainEnd end, OpenDrain entry) {
            return end.target()
                      .equals(entry.target()) && end.acceptId()
                                                    .equals(entry.acceptId());
        }

        /// #3413 P5c, G32: a ledger with an open entry is not removable, because every open entry would leave without an end.
        @Override
        public boolean admitsRemoval() {
            return queue.isEmpty();
        }

        /// The ONE builder of a ledger mutation (G24.1): the commit of `next` over `expected` (absent when no ledger is committed), keyed on
        /// [AetherKey.DrainLedgerKey]. The writer takes its commit from here and never constructs a `Mutation` on the ledger key itself.
        public static KVCommand.Mutation<AetherKey, AetherValue> commitMutation(Option<DrainLedger> expected,
                                                                                DrainLedger next) {
            return new KVCommand.Mutation<>(AetherKey.DrainLedgerKey.INSTANCE,
                                            expected.map(AetherValue.class::cast),
                                            Option.<AetherValue> some(next));
        }

        @SuppressWarnings("JBCT-EX-01")
        private static void requireAtMostOnce(List<?> keys, String where) {
            if (new HashSet<>(keys).size() != keys.size()) {
                throw new IllegalArgumentException("a drain ledger names a key at most once in " + where);
            }
        }
    }

    /// The cluster's lineage and incarnation, under [AetherKey.ClusterIncarnationKey] (#1529 part 1).
    /// `lineageId` names the cluster's history across cold restarts; `incarnation` counts those restarts
    /// and dominates any per-incarnation counter (a consensus revision restarts with the cluster).
    /// `incarnationId` is a ULID minted fresh at every genesis mint, every restore and every `declare-genesis`
    /// (#1529 part 2, #1625, #1533) — and at nothing else: a leader change keeps it (the value is replicated
    /// state). Unlike the number, it is never reused, so two histories that happen to reach the same
    /// incarnation number (a restore whose predecessor never reached the backup, two lineages, or two
    /// clusters restored from one backup at once) stay distinguishable; the KV backup refuses to let one
    /// replace the other's head (#1533, `BACKUP_FORKED`). It is an identity, compared for equality only —
    /// ordering is the number's job.
    ///
    /// [VersionFenced] on `incarnation`, which gives two per-operation guarantees and no more: a genesis
    /// mint against an absent key is first-wins, and a Put through the fence is accepted only as the
    /// immediate successor of the committed value. A Remove is NOT fenced, and a restore deliberately goes
    /// Remove-then-Put to bypass the fence; a restore's monotonicity comes from the floor in
    /// `ClusterIncarnation.restoring`, not from this fence.
    record ClusterIncarnationValue(String lineageId, long incarnation, String incarnationId) implements AetherValue, VersionFenced {
        public static final long GENESIS = 1L;

        public static ClusterIncarnationValue clusterIncarnationValue(String lineageId,
                                                                      long incarnation,
                                                                      String incarnationId) {
            return new ClusterIncarnationValue(lineageId, incarnation, incarnationId);
        }

        /// A brand-new cluster: a fresh lineage at the first incarnation, with a fresh incarnation id.
        public static ClusterIncarnationValue genesis(String lineageId, String incarnationId) {
            return new ClusterIncarnationValue(lineageId, GENESIS, incarnationId);
        }

        /// The same lineage, one incarnation later, under a fresh incarnation id — what a restore commits.
        public ClusterIncarnationValue next(String freshIncarnationId) {
            return new ClusterIncarnationValue(lineageId, incarnation + 1, freshIncarnationId);
        }

        @Override
        public long fenceVersion() {
            return incarnation;
        }
    }

    /// What a restore decision concluded (#1533), under [AetherKey.BackupRestoreKey].
    @Codec
    enum BackupRestoreOutcome {
        /// A restore of `commit` has started and not finished; a new leader resumes the same commit.
        IN_PROGRESS,
        /// The backup at `commit` was restored.
        RESTORED,
        /// Nothing to restore (an empty backup, or `[backup] restore = fresh`); genesis follows.
        FRESH,
        /// The KV already held cluster state — a live cluster is never restored over.
        SKIPPED_EXISTING_STATE,
        /// The deciding leader has no `[backup]` enabled.
        DISABLED,
        /// A blocked restore was abandoned (#3303, restore-authority r3.1 §2 row 10): the gated keys it wrote were removed
        /// and the header is cleared; `removedKeys` counts them.
        ABANDONED,
        /// Wire sentinel: an ordinal this node cannot name decodes here instead of throwing. Not terminal,
        /// so a node that cannot name the outcome keeps its restore gate closed. Must stay LAST.
        UNKNOWN;
        /// Whether the decision is final — the restore gate opens only on these.
        public boolean isTerminal() {
            return this == RESTORED || this == FRESH || this == SKIPPED_EXISTING_STATE || this == DISABLED || this == ABANDONED;
        }
    }

    /// The committed restore decision (#1533). `lineageId`/`incarnation`/`revision` are the restored
    /// document's header and `commit` its backup commit, for [BackupRestoreOutcome#IN_PROGRESS] and
    /// [BackupRestoreOutcome#RESTORED]; empty and zero otherwise.
    ///
    /// The one restore-authority value (#3303, restore-authority r3.1 §2-§3), so it lives only at [AetherKey.BackupRestoreKey]
    /// and every write of it is a leader transaction judged by [#admitsAfter]. An `IN_PROGRESS` marker is split by two
    /// fields: `rejection` (some key `k`: the restore was refused at `k`, REJECTED) and `abandon` (a blocked restore is
    /// being abandoned). `removedKeys` is the count an [BackupRestoreOutcome#ABANDONED] decision records. `rejection` is
    /// none, `abandon` false and `removedKeys` zero unless set.
    record BackupRestoreValue(BackupRestoreOutcome outcome,
                              String lineageId,
                              long incarnation,
                              long revision,
                              String commit,
                              Option<String> rejection,
                              boolean abandon,
                              long removedKeys) implements AetherValue, LeaderAuthorized, RestoreAuthority {
        public static BackupRestoreValue backupRestoreValue(BackupRestoreOutcome outcome,
                                                            String lineageId,
                                                            long incarnation,
                                                            long revision,
                                                            String commit,
                                                            Option<String> rejection,
                                                            boolean abandon,
                                                            long removedKeys) {
            return new BackupRestoreValue(outcome,
                                          lineageId,
                                          incarnation,
                                          revision,
                                          commit,
                                          rejection,
                                          abandon,
                                          removedKeys);
        }

        /// A decision with no `rejection`, no `abandon` and no removed keys.
        public static BackupRestoreValue backupRestoreValue(BackupRestoreOutcome outcome,
                                                            String lineageId,
                                                            long incarnation,
                                                            long revision,
                                                            String commit) {
            return backupRestoreValue(outcome, lineageId, incarnation, revision, commit, none(), false, 0L);
        }

        /// A decision that restores nothing.
        public static BackupRestoreValue decided(BackupRestoreOutcome outcome) {
            return backupRestoreValue(outcome, "", 0L, 0L, "");
        }

        /// The abandoned decision (row 10): the header is cleared, only the count of removed keys remains.
        public static BackupRestoreValue abandoned(long removedKeys) {
            return backupRestoreValue(BackupRestoreOutcome.ABANDONED, "", 0L, 0L, "", none(), false, removedKeys);
        }

        /// The same restore, finished (rows 5 and 8): a `rejection` is dropped.
        public BackupRestoreValue restored() {
            return backupRestoreValue(BackupRestoreOutcome.RESTORED, lineageId, incarnation, revision, commit);
        }

        /// Restore-unit writes are admitted only under an `IN_PROGRESS` marker that is not being abandoned (r3.1 §3).
        @Override
        public boolean admitsUnits() {
            return outcome == BackupRestoreOutcome.IN_PROGRESS && !abandon;
        }

        /// Exactly the `Put` rows of r3.1 §2 (1-10); every other replacement is refused. A committed value that is not a
        /// `BackupRestoreValue` admits nothing.
        @Override
        public boolean admitsAfter(Option<RestoreAuthority> committed) {
            return committed.fold(this::isFirstDecision,
                                  previous -> previous instanceof BackupRestoreValue value && admitsReplacing(value));
        }

        /// Rows 1-4: absent -> (c), FRESH, SKIPPED_EXISTING_STATE, DISABLED.
        private boolean isFirstDecision() {
            return unmarked() && opensADecision(outcome);
        }

        /// The outcomes a first decision may carry; exhaustive, so a new outcome does not compile until it is placed.
        private static boolean opensADecision(BackupRestoreOutcome outcome) {
            return switch (outcome) {
                case IN_PROGRESS, FRESH, SKIPPED_EXISTING_STATE, DISABLED -> true;
                case RESTORED, ABANDONED, UNKNOWN -> false;
            };
        }

        /// Rows 5-7 from (c), rows 8-9 from (c,r), row 10 from (c,a).
        private boolean admitsReplacing(BackupRestoreValue committed) {
            return replacesRestoring(committed) || replacesRejected(committed) || replacesAbandoning(committed);
        }

        /// Rows 5-7: (c) -> RESTORED, (c,r), (c,a), header equal.
        private boolean replacesRestoring(BackupRestoreValue committed) {
            return committed.isRestoring()
                   && sameHeader(committed)
                   && (isFinished() || isRejected() || isAbandoning());
        }

        /// Rows 8-9: (c,r) -> RESTORED, or (c,r) refused at another key, header equal.
        private boolean replacesRejected(BackupRestoreValue committed) {
            return committed.isRejected()
                   && sameHeader(committed)
                   && (isFinished() || isRejectedElsewhere(committed));
        }

        /// Row 10: (c,a) -> ABANDONED.
        private boolean replacesAbandoning(BackupRestoreValue committed) {
            return committed.isAbandoning() && isAbandoned();
        }

        /// Row 9's `k' != k`.
        private boolean isRejectedElsewhere(BackupRestoreValue committed) {
            return isRejected() && !rejection.equals(committed.rejection);
        }

        /// (c): `IN_PROGRESS`, neither refused nor being abandoned.
        private boolean isRestoring() {
            return outcome == BackupRestoreOutcome.IN_PROGRESS && unmarked();
        }

        /// (c,r): `IN_PROGRESS` refused at some key, not being abandoned.
        private boolean isRejected() {
            return outcome == BackupRestoreOutcome.IN_PROGRESS
                   && rejection.isPresent()
                   && !abandon;
        }

        /// (c,a): `IN_PROGRESS` being abandoned, never refused.
        private boolean isAbandoning() {
            return outcome == BackupRestoreOutcome.IN_PROGRESS
                   && rejection.isEmpty()
                   && abandon;
        }

        private boolean isFinished() {
            return outcome == BackupRestoreOutcome.RESTORED && unmarked();
        }

        private boolean isAbandoned() {
            return outcome == BackupRestoreOutcome.ABANDONED && unmarked();
        }

        /// Neither field set: a decision other than `IN_PROGRESS` carrying one is no state of §1 and matches no row.
        private boolean unmarked() {
            return rejection.isEmpty() && !abandon;
        }

        /// "header equal" of §2: the restored document's header and its backup commit.
        private boolean sameHeader(BackupRestoreValue other) {
            return lineageId.equals(other.lineageId)
                   && incarnation == other.incarnation
                   && revision == other.revision
                   && commit.equals(other.commit);
        }
    }

    /// The recovery record of one stream partition, under [AetherKey.StreamPartitionRecoveryKey] (#1596, spec #1569
    /// §7.5.3): `state` and the SET of `reasons` it was flagged for. A flagged partition has no CAUGHT_UP row, no
    /// owner and no reads until operator resolution (AD14) clears it.
    ///
    /// Raising is idempotent (R7-2): [#raised] makes `old ∪ {reason}` and moves CONSISTENT or RESOLVED to FLAGGED,
    /// and when the result equals the committed value nothing is written -- so the same evidence always yields the
    /// same record and the same digest, and a flapping raiser leaves it unchanged, while a NEW reason or storage
    /// changes it, as the operator must see new evidence. [LeaderAuthorized]: only a leader-witnessed transaction
    /// with the exact previous value may write it, so two concurrent raises cannot lose each other's reason.
    /// Candidates, source and resolution (AD7/AD14) extend this record; clearing it is AD14's.
    record StreamPartitionRecoveryValue(PartitionRecoveryState state, Set<PartitionRecoveryReason> reasons) implements AetherValue, LeaderAuthorized {
        public StreamPartitionRecoveryValue {
            reasons = Set.copyOf(reasons);
        }

        public static StreamPartitionRecoveryValue streamPartitionRecoveryValue(PartitionRecoveryState state,
                                                                                Set<PartitionRecoveryReason> reasons) {
            return new StreamPartitionRecoveryValue(state, reasons);
        }

        /// The record after raising `reason` over `committed` (absent: never flagged).
        public static StreamPartitionRecoveryValue raised(Option<StreamPartitionRecoveryValue> committed,
                                                          PartitionRecoveryReason reason) {
            return committed.map(value -> value.with(reason))
                            .or(() -> new StreamPartitionRecoveryValue(PartitionRecoveryState.FLAGGED,
                                                                       Set.of(reason)));
        }

        private StreamPartitionRecoveryValue with(PartitionRecoveryReason reason) {
            var union = new HashSet<>(reasons);

            union.add(reason);

            return new StreamPartitionRecoveryValue(PartitionRecoveryState.FLAGGED, union);
        }
    }

    /// Where a partition's recovery stands (spec #1569 §7.5.3).
    @Codec
    enum PartitionRecoveryState {
        CONSISTENT,
        FLAGGED,
        RESOLVED,
        UNKNOWN
    }

    /// One reason a partition is flagged (spec #1569 §7.5.3): its `kind`, the copy it concerns when it concerns one
    /// (`storageId`: the node id until storage ULID identity exists), and the `evidence` -- deterministic facts
    /// (an offset, a pair of epochs), never a time, so the same evidence raises the same reason.
    @Codec
    record PartitionRecoveryReason(PartitionRecoveryReasonKind kind, Option<String> storageId, String evidence) {
        public static PartitionRecoveryReason partitionRecoveryReason(PartitionRecoveryReasonKind kind,
                                                                      Option<String> storageId,
                                                                      String evidence) {
            return new PartitionRecoveryReason(kind, storageId, evidence);
        }
    }

    /// The reasons of spec #1569 §7.5.3.
    @Codec
    enum PartitionRecoveryReasonKind {
        NO_CANDIDATE,
        HISTORY_MISSING,
        HISTORY_INCOMPLETE,
        MARKED_DIVERGED,
        DIVERGED,
        LOSS_BUDGET,
        CONTESTED,
        CARRIED_OVER,
        LOCAL_MISMATCH,
        DIVERGED_LATE_JOINER,
        UNKNOWN
    }

    /// Durable record of the operator's cluster-wide auto-heal enable/disable flag (#685), keyed by
    /// [AetherKey.AutoHealStateKey]. A read reflects the log applied LOCALLY: the disable becomes
    /// visible on a node when that node applies the committed Put — bounded by consensus latency, not
    /// zero; a node behind on apply answers the previous value until then. Absence of a record for the
    /// singleton key means auto-heal is enabled (the pre-#685 default) — never persisted as an explicit
    /// "enabled" record.
    ///
    /// `disabledAtConfigVersion` is the committed cluster-configuration version the disable was written against (`0` for an enable and
    /// for a disable written with no configuration), and `disabledAtScaling` holds, from that same configuration, the desired count of
    /// every worker source/role and the `target_size` of every declared community, keyed by the subject the hold is raised for. Spec §8.4:
    /// a subject stays held while its own committed value equals the one recorded here; a value an operator commits WHILE disabled differs
    /// and is explicit intent, acted on while auto-heal stays disabled. A commit that leaves a subject's value unchanged releases nothing.
    record AutoHealStateValue(boolean enabled,
                              String reason,
                              long updatedAt,
                              long disabledAtConfigVersion,
                              Map<String, Integer> disabledAtScaling) implements AetherValue {
        public AutoHealStateValue {
            if (reason == null) {
                reason = "";
            }

            disabledAtScaling = Map.copyOf(disabledAtScaling);
        }

        public static AutoHealStateValue autoHealStateValue(boolean enabled, String reason) {
            return new AutoHealStateValue(enabled, reason, System.currentTimeMillis(), 0L, Map.of());
        }

        public static AutoHealStateValue autoHealStateValue(boolean enabled, String reason, long updatedAt) {
            return new AutoHealStateValue(enabled, reason, updatedAt, 0L, Map.of());
        }

        /// A disable that records the configuration it was written against: its version and each subject's scaling value in it.
        public static AutoHealStateValue disabledAt(String reason, long configVersion, Map<String, Integer> scaling) {
            return new AutoHealStateValue(false, reason, System.currentTimeMillis(), configVersion, scaling);
        }
    }

    @Codec
    /// How a node came to be in the cluster. Provenance only — nothing branches on it.
    ///
    /// #964 S2: `UNRECOGNISED` and `UNKNOWN` are DELIBERATELY separate, because they have different
    /// causes and an operator acts differently on each. `UNRECOGNISED` is local and self-inflicted —
    /// a config value this node could not parse, or no value at all — and is fixed by editing
    /// configuration. `UNKNOWN` is the wire sentinel: the node that wrote this record runs a newer
    /// `ProvisioningSource`, and it is fixed by finishing the rolling upgrade.
    ///
    /// Before they were split, both produced `UNKNOWN` and were indistinguishable at the point of use.
    /// That is the same conflation `SliceState` avoids by keeping its sentinel out of `STRING_TO_STATE`
    /// — a decode artifact must not be something a config file can ask for. A diagnostic that cannot
    /// tell its two causes apart has stopped discriminating.
    enum ProvisioningSource {
        CTM,
        MANUAL,
        /// Local: unparseable or absent configuration. Never produced by decoding.
        UNRECOGNISED,
        /// Wire sentinel (#964) — see the type docstring. Must stay LAST.
        UNKNOWN
    }

    record NodeArtifactValue(SliceState state,
                             Option<String> failureReason,
                             boolean fatal,
                             int instanceNumber,
                             List<String> methods,
                             long transitionedAt) implements AetherValue {
        public static NodeArtifactValue nodeArtifactValue(SliceState state) {
            return new NodeArtifactValue(state, Option.none(), false, 0, List.of(), defaultTransitionedAt(state));
        }

        public static NodeArtifactValue nodeArtifactValue(SliceState state, long transitionedAt) {
            return new NodeArtifactValue(state, Option.none(), false, 0, List.of(), transitionedAt);
        }

        /// #930 — carries the same explicit `unrecognised` disposition as
        /// [SliceNodeValue#failedSliceNodeValue(Cause, Unrecognised)], for the same reason.
        ///
        /// **No production caller reaches this factory.** The one production site that builds a FAILED
        /// `NodeArtifactValue`, `NodeDeploymentState.nodeArtifactValueFor`, constructs the record directly, copying
        /// `fatal` across from the already-classified `SliceNodeValue` rather than re-classifying.
        /// So the `fatal` flag is decided exactly once per failure, at `failedSliceNodeValue`. Kept
        /// with the explicit parameter rather than deleted so that a future caller cannot reach a
        /// silent default through it either.
        public static NodeArtifactValue failedNodeArtifactValue(Cause cause, Unrecognised unrecognised) {
            var classified = SliceLoadingFailure.classify(cause, unrecognised);

            return new NodeArtifactValue(SliceState.FAILED,
                                         Option.option(classified.message()),
                                         classified.isFatal(),
                                         0,
                                         List.of(),
                                         0L);
        }

        public static NodeArtifactValue activeNodeArtifactValue(int instanceNumber, List<String> methods) {
            return new NodeArtifactValue(SliceState.ACTIVE,
                                         Option.none(),
                                         false,
                                         instanceNumber,
                                         List.copyOf(methods),
                                         0L);
        }

        public NodeArtifactValue withState(SliceState newState) {
            if (newState == SliceState.ACTIVE) {
                return new NodeArtifactValue(newState, Option.none(), false, instanceNumber, methods, 0L);
            }

            return new NodeArtifactValue(newState, Option.none(), false, 0, List.of(), defaultTransitionedAt(newState));
        }

        public boolean hasEndpoints() {
            return state == SliceState.ACTIVE && !methods.isEmpty();
        }

        private static long defaultTransitionedAt(SliceState state) {
            return state.isTransitional()
                   ? System.currentTimeMillis()
                   : 0L;
        }
    }

    record NodeRoutesValue(List<RouteEntry> routes, Epoch observedCoreEpoch) implements AetherValue {
        public NodeRoutesValue {
            routes = routes == null
                     ? List.of()
                     : List.copyOf(routes);
            if (observedCoreEpoch == null) {
                observedCoreEpoch = Epoch.ZERO;
            }
        }

        /// `security` is the policy the publishing node ENFORCES (its declared policy with the node's security
        /// overrides applied); `declaredSecurity` is the slice-declared policy BEFORE any override (#1659). An
        /// ingress node that does not host the route re-applies ITS OWN committed overrides to `declaredSecurity`,
        /// so an override takes effect -- and a relaxed one relaxes -- at every ingress without waiting for the
        /// hosting nodes to republish.
        ///
        /// `upload`, `maxBodyBytes` and `maxDurationMillis` are the route's declared ingest limits (`max_size`,
        /// `max_duration` in `routes.toml`; zero is "not declared"), so an ingress that does not host the route enforces
        /// them before reading the body. `maxFiles`, `maxFileBytes`, `maxFields` and `maxFieldBytes` are its multipart
        /// part limits (`max_files`, `max_file_size`, `max_fields`, `max_field_size`), checked on the decoded body.
        public record RouteEntry(String httpMethod,
                                 String pathPrefix,
                                 String sliceMethod,
                                 String state,
                                 int weight,
                                 long registeredAt,
                                 String security,
                                 String declaredSecurity,
                                 int pathArity,
                                 List<String> spacers,
                                 List<Integer> spacerSlots,
                                 boolean upload,
                                 long maxBodyBytes,
                                 long maxDurationMillis,
                                 long maxFiles,
                                 long maxFileBytes,
                                 long maxFields,
                                 long maxFieldBytes) {
            public RouteEntry {
                spacers = List.copyOf(spacers);
                spacerSlots = List.copyOf(spacerSlots);
            }

            /// An entry that declares the body and duration limits but no part limits (the shape of the first ingest gate).
            public RouteEntry(String httpMethod,
                              String pathPrefix,
                              String sliceMethod,
                              String state,
                              int weight,
                              long registeredAt,
                              String security,
                              String declaredSecurity,
                              int pathArity,
                              List<String> spacers,
                              List<Integer> spacerSlots,
                              boolean upload,
                              long maxBodyBytes,
                              long maxDurationMillis) {
                this(httpMethod,
                     pathPrefix,
                     sliceMethod,
                     state,
                     weight,
                     registeredAt,
                     security,
                     declaredSecurity,
                     pathArity,
                     spacers,
                     spacerSlots,
                     upload,
                     maxBodyBytes,
                     maxDurationMillis,
                     0L,
                     0L,
                     0L,
                     0L);
            }

            /// An entry that declares no ingest limits (every shape before the upload ingest gate).
            public RouteEntry(String httpMethod,
                              String pathPrefix,
                              String sliceMethod,
                              String state,
                              int weight,
                              long registeredAt,
                              String security,
                              String declaredSecurity,
                              int pathArity,
                              List<String> spacers,
                              List<Integer> spacerSlots) {
                this(httpMethod,
                     pathPrefix,
                     sliceMethod,
                     state,
                     weight,
                     registeredAt,
                     security,
                     declaredSecurity,
                     pathArity,
                     spacers,
                     spacerSlots,
                     false,
                     0L,
                     0L);
            }

            /// An entry that does not carry where its literals sit (every shape before #1206 knew only that they exist).
            public RouteEntry(String httpMethod,
                              String pathPrefix,
                              String sliceMethod,
                              String state,
                              int weight,
                              long registeredAt,
                              String security,
                              String declaredSecurity,
                              int pathArity,
                              List<String> spacers) {
                this(httpMethod,
                     pathPrefix,
                     sliceMethod,
                     state,
                     weight,
                     registeredAt,
                     security,
                     declaredSecurity,
                     pathArity,
                     spacers,
                     List.of());
            }

            public static RouteEntry activeRoute(String httpMethod,
                                                 String pathPrefix,
                                                 String sliceMethod,
                                                 String security) {
                return activeRoute(httpMethod, pathPrefix, sliceMethod, security, security);
            }

            public static RouteEntry activeRoute(String httpMethod,
                                                 String pathPrefix,
                                                 String sliceMethod,
                                                 String security,
                                                 String declaredSecurity) {
                return activeRoute(httpMethod, pathPrefix, sliceMethod, security, declaredSecurity, 0, List.of());
            }

            /// #1678: `pathArity` and `spacers` are the route's SHAPE beyond its base path. Sibling routes of one
            /// slice share `pathPrefix` (`GET /orders/{id}` and `GET /orders/{id}/admin` are both `/orders/`); the
            /// shape is what lets a node that does not host the route pick the sibling a request is served by.
            public static RouteEntry activeRoute(String httpMethod,
                                                 String pathPrefix,
                                                 String sliceMethod,
                                                 String security,
                                                 String declaredSecurity,
                                                 int pathArity,
                                                 List<String> spacers) {
                return activeRoute(httpMethod,
                                   pathPrefix,
                                   sliceMethod,
                                   security,
                                   declaredSecurity,
                                   pathArity,
                                   spacers,
                                   List.of());
            }

            /// #1206: `spacerSlots` says WHERE each literal sits among the trailing segments, so two routes that differ only in
            /// the position of a literal are told apart by whoever reads the committed table (the collision announcer).
            public static RouteEntry activeRoute(String httpMethod,
                                                 String pathPrefix,
                                                 String sliceMethod,
                                                 String security,
                                                 String declaredSecurity,
                                                 int pathArity,
                                                 List<String> spacers,
                                                 List<Integer> spacerSlots) {
                return activeRoute(httpMethod,
                                   pathPrefix,
                                   sliceMethod,
                                   security,
                                   declaredSecurity,
                                   pathArity,
                                   spacers,
                                   spacerSlots,
                                   false,
                                   0L,
                                   0L);
            }

            public static RouteEntry activeRoute(String httpMethod,
                                                 String pathPrefix,
                                                 String sliceMethod,
                                                 String security,
                                                 String declaredSecurity,
                                                 int pathArity,
                                                 List<String> spacers,
                                                 List<Integer> spacerSlots,
                                                 boolean upload,
                                                 long maxBodyBytes,
                                                 long maxDurationMillis) {
                return activeRoute(httpMethod,
                                   pathPrefix,
                                   sliceMethod,
                                   security,
                                   declaredSecurity,
                                   pathArity,
                                   spacers,
                                   spacerSlots,
                                   upload,
                                   maxBodyBytes,
                                   maxDurationMillis,
                                   0L,
                                   0L,
                                   0L,
                                   0L);
            }

            public static RouteEntry activeRoute(String httpMethod,
                                                 String pathPrefix,
                                                 String sliceMethod,
                                                 String security,
                                                 String declaredSecurity,
                                                 int pathArity,
                                                 List<String> spacers,
                                                 List<Integer> spacerSlots,
                                                 boolean upload,
                                                 long maxBodyBytes,
                                                 long maxDurationMillis,
                                                 long maxFiles,
                                                 long maxFileBytes,
                                                 long maxFields,
                                                 long maxFieldBytes) {
                return new RouteEntry(httpMethod,
                                      pathPrefix,
                                      sliceMethod,
                                      "ACTIVE",
                                      100,
                                      System.currentTimeMillis(),
                                      security,
                                      declaredSecurity,
                                      pathArity,
                                      spacers,
                                      spacerSlots,
                                      upload,
                                      maxBodyBytes,
                                      maxDurationMillis,
                                      maxFiles,
                                      maxFileBytes,
                                      maxFields,
                                      maxFieldBytes);
            }

            public static RouteEntry activeRoute(String httpMethod, String pathPrefix, String sliceMethod) {
                return activeRoute(httpMethod, pathPrefix, sliceMethod, "PUBLIC");
            }

            public boolean isRoutable() {
                return "ACTIVE".equals(state) && weight > 0;
            }
        }

        public static NodeRoutesValue empty() {
            return new NodeRoutesValue(List.of(), Epoch.ZERO);
        }

        public static NodeRoutesValue nodeRoutesValue(List<RouteEntry> routes) {
            return new NodeRoutesValue(List.copyOf(routes), Epoch.ZERO);
        }

        public static NodeRoutesValue nodeRoutesValue(List<RouteEntry> routes, Epoch observedCoreEpoch) {
            return new NodeRoutesValue(List.copyOf(routes), observedCoreEpoch);
        }

        public NodeRoutesValue withObservedCoreEpoch(Epoch newEpoch) {
            return new NodeRoutesValue(routes, newEpoch);
        }
    }

    /// Datasource names are cluster-global (`BlueprintArtifactParser` derives them from the
    /// migration script path, so two blueprints using the default layout both claim `"database"`),
    /// therefore the record must name the blueprint that owns the migration set. Ownership is
    /// REQUIRED, not optional: the deploy-time gate in `BlueprintService` refuses to write a record
    /// for a datasource another blueprint already migrates, and the activation gate in
    /// `ClusterDeploymentState.areSchemasReady` matches records to slices by this owner so one
    /// blueprint's failed migration cannot hold an unrelated blueprint's slices.
    ///
    /// `artifactCoords` is the migration source: artifact coordinates, or `set:<id>@<version>`. It is read
    /// only through [#source()]; no reader parses the string by hand.
    record SchemaVersionValue(String datasourceName,
                              int currentVersion,
                              String lastMigration,
                              SchemaStatus status,
                              String artifactCoords,
                              BlueprintId owningBlueprint,
                              int attemptCount,
                              long updatedAt,
                              SchemaReach reachedBy) implements AetherValue {
        public static SchemaVersionValue schemaVersionValue(String datasourceName,
                                                            int currentVersion,
                                                            String lastMigration,
                                                            SchemaStatus status,
                                                            String artifactCoords,
                                                            BlueprintId owningBlueprint) {
            return new SchemaVersionValue(datasourceName,
                                          currentVersion,
                                          lastMigration,
                                          status,
                                          artifactCoords,
                                          owningBlueprint,
                                          0,
                                          System.currentTimeMillis(),
                                          SchemaReach.MIGRATED);
        }

        public static SchemaVersionValue schemaVersionValue(String datasourceName,
                                                            int currentVersion,
                                                            String lastMigration,
                                                            SchemaStatus status,
                                                            String artifactCoords,
                                                            BlueprintId owningBlueprint,
                                                            int attemptCount) {
            return new SchemaVersionValue(datasourceName,
                                          currentVersion,
                                          lastMigration,
                                          status,
                                          artifactCoords,
                                          owningBlueprint,
                                          attemptCount,
                                          System.currentTimeMillis(),
                                          SchemaReach.MIGRATED);
        }

        /// The record of a status or attempt change, or of an undo or baseline outcome: `reachedBy` is stated, never defaulted, so a
        /// writer that only moves the status cannot silently turn an undone or baselined version back into a forward-migrated one (#834).
        public static SchemaVersionValue schemaVersionValue(String datasourceName,
                                                            int currentVersion,
                                                            String lastMigration,
                                                            SchemaStatus status,
                                                            String artifactCoords,
                                                            BlueprintId owningBlueprint,
                                                            int attemptCount,
                                                            SchemaReach reachedBy) {
            return new SchemaVersionValue(datasourceName,
                                          currentVersion,
                                          lastMigration,
                                          status,
                                          artifactCoords,
                                          owningBlueprint,
                                          attemptCount,
                                          System.currentTimeMillis(),
                                          reachedBy);
        }

        /// The typed reading of `artifactCoords`: [MigrationSourceError.Absent] when blank,
        /// [MigrationSourceError.Malformed] when it is neither artifact coordinates nor `set:<id>@<version>`.
        public Result<MigrationSource> source() {
            return MigrationSource.migrationSource(artifactCoords);
        }

        /// The same record with only `status` replaced — every other field, `updatedAt` included, kept.
        public SchemaVersionValue withStatus(SchemaStatus newStatus) {
            return new SchemaVersionValue(datasourceName,
                                          currentVersion,
                                          lastMigration,
                                          newStatus,
                                          artifactCoords,
                                          owningBlueprint,
                                          attemptCount,
                                          updatedAt,
                                          reachedBy);
        }
    }

    /// `lockVersion` is the lost-update fence (RFC-0018, #570) added for #766: the lock claim is a
    /// compare-and-put on this chain, so two nodes that both read the lock free (absent OR expired)
    /// and both write cannot both commit — the applier accepts only the immediate successor of the
    /// committed version, and a first write against an absent key. The acquirer derives the version
    /// from the committed value ([#nextVersion]) and confirms after its apply resolves by re-reading
    /// the committed value and comparing it to the one it wrote ([VersionFenced]'s protocol).
    ///
    /// #806: the holder renews the lease while it works (each renewal is the next `lockVersion` with a
    /// later `expiresAt`), and the lock is a [WitnessedRemoval] — its release carries the value the holder
    /// last wrote, so a holder whose claim was superseded cannot delete its successor's lock.
    ///
    /// Wire-format note: this adds a record component to a committed AetherValue (generated codec and
    /// `KVStoreSerializer` text form both change), following the #805 `outcomeVersion` precedent. rc4
    /// promises no cross-rc wire compatibility; that contract is #434/#666's.
    record SchemaMigrationLockValue(String datasourceName,
                                    NodeId heldBy,
                                    long acquiredAt,
                                    long expiresAt,
                                    long lockVersion) implements AetherValue, WitnessedRemoval {
        /// The version a claim against an ABSENT key carries; the applier does not fence a first write.
        public static final long FIRST_VERSION = 1L;

        public static SchemaMigrationLockValue schemaMigrationLockValue(String datasourceName,
                                                                        NodeId heldBy,
                                                                        long ttlMs,
                                                                        long lockVersion) {
            var now = System.currentTimeMillis();

            return new SchemaMigrationLockValue(datasourceName, heldBy, now, now + ttlMs, lockVersion);
        }

        public boolean isExpired() {
            return System.currentTimeMillis() > expiresAt;
        }

        /// The version a claim that takes over THIS committed value (held-and-expired) must carry.
        public long nextVersion() {
            return lockVersion + 1;
        }

        @Override
        public long fenceVersion() {
            return lockVersion;
        }
    }

    /// How a datasource's `currentVersion` was reached (#834): by a forward migration, by an operator undo, or by an operator
    /// baseline. A publish that declares a version above an `UNDONE` or `BASELINED` record would re-apply what the operator removed or
    /// skipped, so `BlueprintService` refuses it unless forced.
    @Codec
    enum SchemaReach {
        MIGRATED,
        UNDONE,
        BASELINED,
        /// Wire sentinel, same contract as `SchemaStatus.UNKNOWN`: an ordinal this node cannot name decodes here. Treated as
        /// forward-migrated (no guard), because an unreadable value must not block a publish. Must stay LAST.
        UNKNOWN;
        /// Whether a publish declaring a higher version would re-apply what an operator intervention left out.
        public boolean guardsRepublish() {
            return this == UNDONE || this == BASELINED;
        }
    }

    @Codec
    enum SchemaStatus {
        PENDING,
        MIGRATING,
        COMPLETED,
        FAILED,
        /// Wire sentinel (#964): an ordinal this node cannot name decodes here instead of throwing.
        /// Never re-arms a migration -- an unreadable schema status must not start one.
        /// Must stay LAST -- a new constant appended after it, or inserted before it, is read as
        /// UNKNOWN by an older node either way.
        UNKNOWN;
        /// Whether the operator's retry lever (`POST /api/v1/schema/retry/{datasource}`, `aether schema retry`) accepts a record in
        /// this status: FAILED (a permanently failed migration) and PENDING (#724: a migration that never ran). MIGRATING already has a
        /// runner in flight, and re-arming a COMPLETED record would replay a migration nothing marked failed. The retry route and the
        /// cluster FSM's stall warning (#2773) both ask this, so the warning names the lever only when the route would accept it.
        public boolean canRetryManually() {
            return this == FAILED || this == PENDING;
        }
    }

    /// Committed assignee of one consumer group's partition (#1271). Written by the leader-only
    /// `ConsumerAssignmentWriter`; read by every node's attach admission and by the applier's cross-key
    /// guard on [StreamCursorCheckpointValue] writes. `epoch` is `Epoch(rabiaTerm, assignmentTerm)`, so it
    /// advances on a leader change and on every same-term reassignment; [EpochBearing] fences a deposed
    /// leader's stale write to this record. Replaces the never-used `StreamPartitionAssignmentValue`.
    record ConsumerAssignmentValue(NodeId assignee,
                                   Epoch epoch,
                                   long assignmentTerm,
                                   HlcTimestamp assignedAt,
                                   Option<String> member) implements AetherValue, EpochBearing<Epoch>, AssignmentTokenBearing {
        /// The token a checkpoint must carry to be admitted: this exact assignee at this exact epoch.
        /// Equality on both halves is what makes an A→B→A flap refuse A's writes from its FIRST tenure.
        /// `member` names the consumer-group member the assignment was granted to; a token with a member equals only
        /// a token with the same member, and a no-member token equals only a no-member token.
        @Codec
        public record AssignmentToken(NodeId assignee, Epoch epoch, Option<String> member) {
            public static AssignmentToken assignmentToken(NodeId assignee, Epoch epoch, Option<String> member) {
                return new AssignmentToken(assignee, epoch, member);
            }

            /// Shim for callers that predate `member`: a no-member token. Removed at S1a-4d, once S1a-1b has moved
            /// every production caller to the member-taking factory.
            public static AssignmentToken assignmentToken(NodeId assignee, Epoch epoch) {
                return assignmentToken(assignee, epoch, none());
            }
        }

        @Override
        public Epoch fenceEpoch() {
            return epoch;
        }

        @Override
        public Object guardToken() {
            return token();
        }

        public AssignmentToken token() {
            return AssignmentToken.assignmentToken(assignee, epoch, member);
        }

        public static ConsumerAssignmentValue consumerAssignmentValue(NodeId assignee,
                                                                      Epoch epoch,
                                                                      long assignmentTerm,
                                                                      HlcTimestamp assignedAt,
                                                                      Option<String> member) {
            return new ConsumerAssignmentValue(assignee, epoch, assignmentTerm, assignedAt, member);
        }

        /// Shim for callers that predate `member`: a no-member assignment. Removed at S1a-4d, once S1a-1b has moved
        /// every production caller to the member-taking factory.
        public static ConsumerAssignmentValue consumerAssignmentValue(NodeId assignee,
                                                                      Epoch epoch,
                                                                      long assignmentTerm,
                                                                      HlcTimestamp assignedAt) {
            return consumerAssignmentValue(assignee, epoch, assignmentTerm, assignedAt, none());
        }
    }

    /// Consensus-visible consumer cursor (#488), guarded THREE times by the applier: `token` names the committed
    /// assignment it was written under (#1271 — admitted only while that token is the committed
    /// [ConsumerAssignmentValue]'s, `AssignmentGuarded`), `rewindIncarnation`/`rewindGeneration`/
    /// `rewindSequence` are the [RewindEpoch] it was committed under (#1333 — through [EpochBearing] a put stamped with a STRICTLY
    /// older epoch is refused, so a zombie consumer's pre-rewind checkpoint cannot move the cursor forward
    /// again; `0/0` for a group never rewound), and through [ScopedMonotonic] the committed offset never decreases
    /// inside one [CursorScope] `(rewind epoch, owner epoch)` (#1961, I-18 — a late periodic commit or a stale tenure's
    /// write at the same scope cannot step the cursor back; a strictly newer scope, an operator rewind or a KIP-320
    /// re-seek, may). The arms are pure predicates the applier ORs, so a checkpoint lands only when ALL admit it,
    /// whichever is evaluated first.
    ///
    /// `rewind` marks the REWIND RECORD itself — the put a projection rebuild makes to move the group's
    /// cursor under a freshly minted epoch. It MINTS that epoch ([EpochBearing#mintsEpoch]), so the applier
    /// refuses it unless strictly newer than the committed record; a consumer's checkpoint (`rewind = false`)
    /// at the SAME epoch stays accepted. The rewind record carries the committed assignee's token like any
    /// other write to this key — a rebuild on a node the record does not name is refused by the guard.
    record StreamCursorCheckpointValue(long committedOffset,
                                       long commitTimestamp,
                                       ConsumerAssignmentValue.AssignmentToken token,
                                       long rewindIncarnation,
                                       long rewindGeneration,
                                       long rewindSequence,
                                       boolean rewind,
                                       Epoch ownerEpoch) implements AetherValue, AssignmentTokenBearing, EpochBearing<RewindEpoch>, ScopedMonotonic<CursorScope> {
        @Override
        public Object guardToken() {
            return token;
        }

        /// The advance-only scope (#1961, I-18), derived from the components; never encoded.
        @Override
        public CursorScope scope() {
            return CursorScope.cursorScope(rewindEpoch(), ownerEpoch);
        }

        @Override
        public long watermark() {
            return committedOffset;
        }

        public static StreamCursorCheckpointValue streamCursorCheckpointValue(long committedOffset,
                                                                              ConsumerAssignmentValue.AssignmentToken token) {
            return streamCursorCheckpointValue(committedOffset, token, RewindEpoch.NONE);
        }

        public static StreamCursorCheckpointValue streamCursorCheckpointValue(long committedOffset,
                                                                              ConsumerAssignmentValue.AssignmentToken token,
                                                                              RewindEpoch epoch) {
            return streamCursorCheckpointValue(committedOffset, token, epoch, Epoch.ZERO);
        }

        /// A checkpoint that also records the owner epoch the cursor was read under (#1873, KIP-320): a resume presents it to
        /// the partition's owner, which refuses a cursor that belongs to a replaced lineage. [Epoch#ZERO] is "no claim".
        public static StreamCursorCheckpointValue streamCursorCheckpointValue(long committedOffset,
                                                                              ConsumerAssignmentValue.AssignmentToken token,
                                                                              RewindEpoch epoch,
                                                                              Epoch ownerEpoch) {
            return new StreamCursorCheckpointValue(committedOffset,
                                                   System.currentTimeMillis(),
                                                   token,
                                                   epoch.incarnation(),
                                                   epoch.generation(),
                                                   epoch.rewind(),
                                                   false,
                                                   ownerEpoch);
        }

        /// The rewind record: the group's cursor moved to `fromOffset` under the minted `epoch`, written
        /// under the committed assignment `token`.
        public static StreamCursorCheckpointValue rewindRecord(long fromOffset,
                                                               ConsumerAssignmentValue.AssignmentToken token,
                                                               RewindEpoch epoch) {
            return new StreamCursorCheckpointValue(fromOffset,
                                                   System.currentTimeMillis(),
                                                   token,
                                                   epoch.incarnation(),
                                                   epoch.generation(),
                                                   epoch.rewind(),
                                                   true,
                                                   Epoch.ZERO);
        }

        public RewindEpoch rewindEpoch() {
            return RewindEpoch.rewindEpoch(rewindIncarnation, rewindGeneration, rewindSequence);
        }

        @Override
        public RewindEpoch fenceEpoch() {
            return rewindEpoch();
        }

        @Override
        public boolean mintsEpoch() {
            return rewind;
        }
    }

    /// Payload of an [AetherKey.EntityKeyspaceRegistrationKey] — the fact the leader-only ownership
    /// writer cannot derive for itself: how many `(entity:<keyspace>, partition)` arcs the keyspace
    /// spreads over, so it can mint an ownership record for each. Taken from the keyspace's
    /// `DurableEntityConfig.partitionCount` at provisioning time, which is the first moment it is known
    /// (the manifest carries only the config SECTION name, not the section's contents). The OTHER fact
    /// the writer needs — which nodes host the keyspace — lives in the per-node KEY, not here: the set
    /// of committed registration keys IS the hosting set.
    record EntityKeyspaceRegistrationValue(int partitionCount) implements AetherValue {
        public static EntityKeyspaceRegistrationValue entityKeyspaceRegistrationValue(int partitionCount) {
            return new EntityKeyspaceRegistrationValue(partitionCount);
        }
    }

    record StreamRegistrationValue(NodeId nodeId, String consumerGroup, boolean batchMode, String eventType) implements AetherValue {
        public static StreamRegistrationValue streamRegistrationValue(NodeId nodeId,
                                                                      String consumerGroup,
                                                                      boolean batchMode,
                                                                      String eventType) {
            return new StreamRegistrationValue(nodeId, consumerGroup, batchMode, eventType);
        }
    }

    /// `walBytes` (#634-3): live stream-WAL bytes on the reporting node — non-zero only for the
    /// `streams` instance, whose disk footprint was otherwise under-reported by the entire WAL (the
    /// WAL is a sibling directory of the segment store, not a tier).
    record StorageStatusValue(String instanceName,
                              List<TierStatus> tiers,
                              String readinessState,
                              boolean isReadReady,
                              boolean isWriteReady,
                              long lastSnapshotEpoch,
                              long lastSnapshotTimestamp,
                              long walBytes,
                              long updatedAt) implements AetherValue {
        public record TierStatus(String level, long usedBytes, long maxBytes) {
            public static TierStatus tierStatus(String level, long usedBytes, long maxBytes) {
                return new TierStatus(level, usedBytes, maxBytes);
            }
        }

        public static StorageStatusValue storageStatusValue(String instanceName,
                                                            List<TierStatus> tiers,
                                                            String readinessState,
                                                            boolean isReadReady,
                                                            boolean isWriteReady,
                                                            long lastSnapshotEpoch,
                                                            long lastSnapshotTimestamp,
                                                            long walBytes) {
            return new StorageStatusValue(instanceName,
                                          List.copyOf(tiers),
                                          readinessState,
                                          isReadReady,
                                          isWriteReady,
                                          lastSnapshotEpoch,
                                          lastSnapshotTimestamp,
                                          walBytes,
                                          System.currentTimeMillis());
        }
    }

    /// Desired cluster shape, per source and per role (RFC-0017 C1).
    ///
    /// `desiredTopology` REPLACES the former stored `coreCount`. That field was a core-only scalar
    /// that scale operations rewrote while leaving `tomlContent` untouched, so after any scale the
    /// two representations of desired size disagreed — and it could not express
    /// "3 cores in hetzner-eu + 5 workers in aws-us" at all, which is what cores need in order to
    /// provision workers themselves.
    ///
    /// [#coreCount] is now DERIVED from this map rather than stored alongside it, so the two can
    /// never drift: there is one authoritative representation and one way to read it.
    ///
    /// The role is carried as a `String` because `aether/slice` deliberately does not depend on
    /// `aether-config` (where `NodeRole` lives); the deployment layer converts at its boundary.
    record TopologyEntry(String sourceName, String role, int count) {
        public static final String CORE_ROLE = "core";

        public static TopologyEntry topologyEntry(String sourceName, String role, int count) {
            return new TopologyEntry(sourceName, role, count);
        }

        public boolean isCore() {
            return CORE_ROLE.equalsIgnoreCase(role);
        }
    }

    /// The committed cluster configuration.
    ///
    /// `tomlContent` is TYPED by whether an operator source configuration exists (#1812): [Option#none()]
    /// is the self-bootstrap seed ([#bootstrapSeed]), written at formation before any `cluster apply`, and
    /// [Option#some] carries the committed, parseable TOML. The seed used to be the empty string, so "no
    /// config yet" and "config" shared one type and each reader distinguished them ad hoc: some guarded
    /// with `isBlank()`, others parsed unguarded and failed on the seed with "no config_version", which
    /// disabled provisioning on every seed-only cluster. A reader now cannot reach the TOML without
    /// deciding what the seed means.
    record ClusterConfigValue(Option<String> tomlContent,
                              String clusterName,
                              String version,
                              List<TopologyEntry> desiredTopology,
                              int coreMin,
                              int coreMax,
                              String deploymentType,
                              long configVersion,
                              long updatedAt) implements AetherValue, VersionFenced {
        public ClusterConfigValue {
            desiredTopology = List.copyOf(desiredTopology);
        }

        /// Gives the length of the document, not its text; the component keeps it.
        @Override
        public String toString() {
            return "ClusterConfigValue[tomlContent=" + tomlContent.map(text -> text.length() + " characters")
                 + ", clusterName=" + clusterName
                 + ", version=" + version
                 + ", desiredTopology=" + desiredTopology
                 + ", coreMin=" + coreMin
                 + ", coreMax=" + coreMax
                 + ", deploymentType=" + deploymentType
                 + ", configVersion=" + configVersion
                 + ", updatedAt=" + updatedAt
                 + "]";
        }

        /// Lost-update fence version (RFC-0018, #570): the applier rejects a `Put` of this value
        /// unless its `configVersion` is the immediate successor of the committed one. Every write
        /// site therefore derives from the CURRENT committed value and bumps by exactly one — which
        /// all six existing sites already did ([#withDesiredCount] and friends bump; the two
        /// bootstrap seeds write against an absent key, which the fence does not guard). A rejected
        /// write is invisible in the apply result, so writers confirm by re-reading
        /// committed state and checking their change landed.
        @Override
        public long fenceVersion() {
            return configVersion;
        }

        /// Derived — never stored. Total CORE nodes across every source.
        public int coreCount() {
            return desiredTopology.stream()
                                  .filter(TopologyEntry::isCore)
                                  .mapToInt(TopologyEntry::count)
                                  .sum();
        }

        /// Desired count for one (source, role), or 0 when the pair is not in the topology.
        public int desiredCountFor(String sourceName, String role) {
            return desiredTopology.stream()
                                  .filter(entry -> entry.sourceName()
                                                        .equals(sourceName) && entry.role()
                                                                                    .equalsIgnoreCase(role))
                                  .mapToInt(TopologyEntry::count)
                                  .findFirst()
                                  .orElse(0);
        }

        /// Sources declaring an entry for `role`, in topology order, without duplicates.
        ///
        /// This is what makes "scale cores to N" answerable without guessing: exactly one source
        /// means the request is unambiguous, several means it genuinely does not say which source
        /// absorbs the change. The former core-only scalar hid that distinction by overwriting a
        /// single number regardless.
        public List<String> sourcesWithRole(String role) {
            return desiredTopology.stream()
                                  .filter(entry -> entry.role()
                                                        .equalsIgnoreCase(role))
                                  .map(TopologyEntry::sourceName)
                                  .distinct()
                                  .toList();
        }

        /// True when the topology already declares this (source, role).
        ///
        /// [#withDesiredCount] APPENDS an absent pair, which is right for composing a topology and
        /// wrong for a scale request: a mistyped source name would silently become a new entry that
        /// provisioning then tries to satisfy. Scale callers gate on this first.
        public boolean declares(String sourceName, String role) {
            return desiredTopology.stream()
                                  .anyMatch(entry -> entry.sourceName()
                                                          .equals(sourceName) && entry.role()
                                                                                      .equalsIgnoreCase(role));
        }

        /// Replace the desired count for one (source, role), preserving every other entry, and bump
        /// the config version. Adds the pair when absent.
        public ClusterConfigValue withDesiredCount(String sourceName, String role, int count) {
            var updated = new ArrayList<TopologyEntry>();
            var replaced = false;

            for (var entry : desiredTopology) {
                if (entry.sourceName().equals(sourceName) && entry.role().equalsIgnoreCase(role)) {
                    updated.add(new TopologyEntry(sourceName, role, count));
                    replaced = true;
                } else {
                    updated.add(entry);
                }
            }

            if (!replaced) {
                updated.add(new TopologyEntry(sourceName, role, count));
            }

            return new ClusterConfigValue(tomlContent,
                                          clusterName,
                                          version,
                                          List.copyOf(updated),
                                          coreMin,
                                          coreMax,
                                          deploymentType,
                                          configVersion + 1,
                                          System.currentTimeMillis());
        }

        /// The self-bootstrap seed: desired shape only, no operator source configuration.
        public static ClusterConfigValue bootstrapSeed(String clusterName,
                                                       String version,
                                                       List<TopologyEntry> desiredTopology,
                                                       int coreMin,
                                                       int coreMax,
                                                       String deploymentType,
                                                       long configVersion) {
            return new ClusterConfigValue(Option.none(),
                                          clusterName,
                                          version,
                                          desiredTopology,
                                          coreMin,
                                          coreMax,
                                          deploymentType,
                                          configVersion,
                                          System.currentTimeMillis());
        }

        /// A committed operator configuration; `tomlContent` is the applied, parsed-and-validated TOML.
        public static ClusterConfigValue clusterConfigValue(String tomlContent,
                                                            String clusterName,
                                                            String version,
                                                            List<TopologyEntry> desiredTopology,
                                                            int coreMin,
                                                            int coreMax,
                                                            String deploymentType,
                                                            long configVersion) {
            return new ClusterConfigValue(Option.some(tomlContent),
                                          clusterName,
                                          version,
                                          desiredTopology,
                                          coreMin,
                                          coreMax,
                                          deploymentType,
                                          configVersion,
                                          System.currentTimeMillis());
        }

        public static ClusterConfigValue clusterConfigValue(String tomlContent,
                                                            String clusterName,
                                                            String version,
                                                            List<TopologyEntry> desiredTopology,
                                                            int coreMin,
                                                            int coreMax,
                                                            String deploymentType,
                                                            long configVersion,
                                                            long updatedAt) {
            return new ClusterConfigValue(Option.some(tomlContent),
                                          clusterName,
                                          version,
                                          desiredTopology,
                                          coreMin,
                                          coreMax,
                                          deploymentType,
                                          configVersion,
                                          updatedAt);
        }

        public ClusterConfigValue withIncrementedVersion() {
            return new ClusterConfigValue(tomlContent,
                                          clusterName,
                                          version,
                                          desiredTopology,
                                          coreMin,
                                          coreMax,
                                          deploymentType,
                                          configVersion + 1,
                                          System.currentTimeMillis());
        }
    }

    /// [TransitionFenced] (#4582): a write built from an older state never gives a key back. See [#admitsFrom].
    record ApiKeyValue(String keyId,
                       String keyHash,
                       long createdAt,
                       long expiresAt,
                       String status,
                       long revokedAt,
                       long gracePeriodMs,
                       String authorizationRole) implements AetherValue, TransitionFenced {
        static final String ACTIVE = "ACTIVE";
        static final String REVOKED = "REVOKED";
        static final String EXPIRED = "EXPIRED";
        public static final String DEFAULT_ROLE = "VIEWER";

        /// Leaves the key hash out; the component keeps it.
        @Override
        public String toString() {
            return "ApiKeyValue[keyId=" + keyId
                 + ", createdAt=" + createdAt
                 + ", expiresAt=" + expiresAt
                 + ", status=" + status
                 + ", revokedAt=" + revokedAt
                 + ", gracePeriodMs=" + gracePeriodMs
                 + ", authorizationRole=" + authorizationRole
                 + "]";
        }

        public static ApiKeyValue apiKeyValue(String keyId, String keyHash, long gracePeriodMs) {
            return new ApiKeyValue(keyId,
                                   keyHash,
                                   System.currentTimeMillis(),
                                   - 1,
                                   ACTIVE,
                                   - 1,
                                   gracePeriodMs,
                                   DEFAULT_ROLE);
        }

        public static ApiKeyValue apiKeyValue(String keyId,
                                              String keyHash,
                                              long gracePeriodMs,
                                              String authorizationRole) {
            return new ApiKeyValue(keyId,
                                   keyHash,
                                   System.currentTimeMillis(),
                                   - 1,
                                   ACTIVE,
                                   - 1,
                                   gracePeriodMs,
                                   authorizationRole);
        }

        public static ApiKeyValue apiKeyValue(String keyId,
                                              String keyHash,
                                              long createdAt,
                                              long expiresAt,
                                              String status,
                                              long revokedAt,
                                              long gracePeriodMs,
                                              String authorizationRole) {
            return new ApiKeyValue(keyId,
                                   keyHash,
                                   createdAt,
                                   expiresAt,
                                   status,
                                   revokedAt,
                                   gracePeriodMs,
                                   authorizationRole);
        }

        public boolean isActive() {
            return ACTIVE.equals(status);
        }

        public boolean isRevoked() {
            return REVOKED.equals(status);
        }

        private boolean isExpired() {
            return EXPIRED.equals(status);
        }

        /// A first write is admitted. A replacement keeps the credential (hash, creation and role, so creating an id
        /// that exists is refused), never moves the end of validity later, keeps a revocation revoked and lets an
        /// expired key be revoked only without grace.
        @Override
        public boolean admitsFrom(Option<Object> committed) {
            return committed.filter(ApiKeyValue.class::isInstance)
                            .map(ApiKeyValue.class::cast)
                            .map(this::isStepFrom)
                            .or(true);
        }

        private boolean isStepFrom(ApiKeyValue committed) {
            return isSameCredential(committed)
                   && switch (committed.status) {
                case ACTIVE -> validUntil() <= committed.validUntil();
                case REVOKED -> isRevoked() && validUntil() <= committed.validUntil();
                case EXPIRED -> isExpired() || isRevoked() && gracePeriodMs == 0;
                case null, default -> false;
            };
        }

        private boolean isSameCredential(ApiKeyValue other) {
            return keyHash.equals(other.keyHash)
                   && createdAt == other.createdAt
                   && authorizationRole.equals(other.authorizationRole);
        }

        /// Nothing removes a key record today; the fence adds no rule for it.
        @Override
        public boolean admitsRemoval() {
            return true;
        }

        /// Every state is legal for a restore: revoked and expired records are what a backup has to bring back.
        @Override
        public Option<Cause> restoreRefusal() {
            return none();
        }

        public boolean isInGracePeriod() {
            return isRevoked() && isValidForAuth();
        }

        /// Valid before the end computed from this record; neither [#withRevoked] nor [#withExpired] moves that end
        /// later.
        public boolean isValidForAuth() {
            return System.currentTimeMillis() < validUntil();
        }

        /// The key stays valid for `gracePeriod` milliseconds from now, never past its expiry or the end of an earlier
        /// revocation. A repeated revocation keeps the first `revokedAt`.
        public ApiKeyValue withRevoked(long gracePeriod) {
            var now = System.currentTimeMillis();
            var firstRevokedAt = isRevoked() && revokedAt > 0
                                 ? revokedAt
                                 : now;

            return new ApiKeyValue(keyId,
                                   keyHash,
                                   createdAt,
                                   expiresAt,
                                   REVOKED,
                                   firstRevokedAt,
                                   graceFrom(firstRevokedAt, now, gracePeriod),
                                   authorizationRole);
        }

        /// A requested grace past the range of `long` is cut to the largest end a record can hold.
        private long graceFrom(long firstRevokedAt, long now, long requested) {
            var end = Math.min(validUntil(), endOfGrace(now, Math.min(requested, Long.MAX_VALUE - now)));

            return now < end
                   ? Math.max(0L, end - firstRevokedAt)
                   : 0L;
        }

        /// The first moment the key is no longer valid; not positive when it is not valid at any time.
        private long validUntil() {
            return switch (status) {
                case ACTIVE -> expiry();
                case REVOKED -> Math.min(expiry(), endOfGrace(revokedAt, gracePeriodMs));
                case null, default -> 0L;
            };
        }

        private long expiry() {
            return expiresAt > 0
                   ? expiresAt
                   : Long.MAX_VALUE;
        }

        /// No grace means no validity, whatever the clock of the reading node says. A sum past the range of `long` is
        /// negative, so such a record is not valid at any time.
        private static long endOfGrace(long from, long grace) {
            return from <= 0 || grace <= 0
                   ? 0L
                   : from + grace;
        }

        public ApiKeyValue withExpired() {
            return new ApiKeyValue(keyId,
                                   keyHash,
                                   createdAt,
                                   expiresAt,
                                   EXPIRED,
                                   revokedAt,
                                   gracePeriodMs,
                                   authorizationRole);
        }
    }

    record ApiKeyAuditValue(String keyId, String action, long timestamp, String operatorHint) implements AetherValue {
        public static final String ACTION_CREATED = "CREATED";
        public static final String ACTION_ROTATED = "ROTATED";
        public static final String ACTION_REVOKED = "REVOKED";
        public static final String ACTION_EXPIRED = "EXPIRED";

        public static ApiKeyAuditValue apiKeyAuditValue(String keyId, String action, String operatorHint) {
            return new ApiKeyAuditValue(keyId, action, System.currentTimeMillis(), operatorHint);
        }

        public static ApiKeyAuditValue apiKeyAuditValue(String keyId,
                                                        String action,
                                                        long timestamp,
                                                        String operatorHint) {
            return new ApiKeyAuditValue(keyId, action, timestamp, operatorHint);
        }
    }

    /// One partition's consumer assignment, written by the group coordinator on every rebalance.
    ///
    /// [EpochBearing] on `epoch` (#2626): Rabia prefers submission-time order for pending batches but does not
    /// guarantee it, so two rebalances submitted within one commit latency can commit the OLDER assignment
    /// last — a new
    /// consumer starved, or a departed one keeping its partitions, with nothing to re-derive it. Every rebalance
    /// stamps all its partitions with `Epoch(incarnation, leaderTerm, counter)`, and the applier refuses a Put
    /// whose epoch is strictly older than the committed one, so the newest rebalance stands whatever order the
    /// batches commit in.
    ///
    /// The leader term dominates the counter, which closes what a bare counter could not: a successor leader
    /// always stamps above its predecessor (no lagging-seed refusal, no equal-stamp tie between two leaders), and a
    /// deposed leader's late batch carries a lower term and is refused. Within one term a single coordinator owns
    /// the counter, so two distinct rebalances never share an epoch. `assignedAt` is for operator diagnosis only,
    /// never for ordering.
    ///
    /// #3041: also [AssignmentTokenBearing] on `streamIncarnation`, the life of the stream the rebalance was derived for.
    /// [AetherKey.ConsumerGroupKey] is guarded by the stream's committed [StreamConfigValue], so the applier admits this
    /// value only while that very life is committed: a batch derived before the stream was deleted, or recreated, is
    /// refused whatever its epoch.
    ///
    /// @param epoch             the rebalance this assignment belongs to; strictly increases from one rebalance to the next
    /// @param streamIncarnation the committed incarnation of the stream life this assignment belongs to
    record ConsumerGroupValue(NodeId assignedTo,
                              String consumerId,
                              long assignedAt,
                              Epoch epoch,
                              long streamIncarnation) implements AetherValue, ConsumerGroupEntry, EpochBearing<Epoch>, AssignmentTokenBearing {
        @Override
        public Epoch fenceEpoch() {
            return epoch;
        }

        @Override
        public Object guardToken() {
            return streamIncarnation;
        }

        public static ConsumerGroupValue consumerGroupValue(NodeId assignedTo,
                                                            String consumerId,
                                                            Epoch epoch,
                                                            long streamIncarnation) {
            return new ConsumerGroupValue(assignedTo, consumerId, System.currentTimeMillis(), epoch, streamIncarnation);
        }
    }

    /// #2635: the empty group's release of one partition. An absent key cannot refuse a stale `Put` (the applier's fence
    /// compares only against a committed value), so a rebalance batch derived before the last member left, committing
    /// after the clear, would resurrect the departed owner. The clear therefore WRITES this value at its freshly minted
    /// epoch for every partition: it shares [ConsumerGroupValue]'s fence kind (an `Epoch`), so the applier refuses any
    /// older assignment `Put` over it, and the registry reads it as "no owner".
    ///
    /// #3041: the tombstone is the record that refuses an older join while its life is committed. Its
    /// `streamIncarnation` names the stream life it was written for, and the key's stream guard refuses every write of
    /// a life that is not the committed one: once the stream is deleted, or recreated as a new life, no older-epoch
    /// join of the old life can commit, so the tombstone of a dead life refuses nothing the guard does not and may be
    /// removed. While the life is committed it stays (the epoch fence refuses the older join) until the next
    /// rebalance overwrites it.
    ///
    /// @param epoch             the clear this tombstone belongs to; strictly newer than every assignment it releases
    /// @param streamIncarnation the committed incarnation of the stream life this tombstone belongs to
    record ConsumerGroupTombstone(Epoch epoch, long streamIncarnation) implements AetherValue, ConsumerGroupEntry, EpochBearing<Epoch>, AssignmentTokenBearing {
        @Override
        public Epoch fenceEpoch() {
            return epoch;
        }

        @Override
        public Object guardToken() {
            return streamIncarnation;
        }

        public static ConsumerGroupTombstone consumerGroupTombstone(Epoch epoch, long streamIncarnation) {
            return new ConsumerGroupTombstone(epoch, streamIncarnation);
        }
    }

    /// #1278: fenced on the stream's incarnation ([IncarnationFenced]), so while a life of the name is committed no
    /// other life can commit over it — concurrent first creates resolve first-wins, and a recreate commits only after
    /// the removal of the old life has applied.
    ///
    /// #3564: also [TransitionFenced], for the writes the life fence admits (the same life, or a committed incarnation of 0): a
    /// config that changes a setting fixed for the life of a stream ([StreamConfigChange#refusedChange]) is refused, whoever
    /// writes it. So a node that holds the stream and a node that first sees it from the committed value enforce the same ones.
    record StreamConfigValue(StreamConfig config, long createdAt) implements AetherValue, IncarnationFenced, TransitionFenced, AssignmentTokenBearing {
        @Override
        public long fenceIncarnation() {
            return config.incarnation();
        }

        /// #3041: the authority a [AetherKey.ConsumerGroupKey] write is checked against: the committed life of the stream.
        @Override
        public Object guardToken() {
            return config.incarnation();
        }

        /// A first write is always admitted. A committed value of another type cannot sit under the key; it is read as no value.
        @Override
        public boolean admitsFrom(Option<Object> committed) {
            return committed.filter(StreamConfigValue.class::isInstance)
                            .map(StreamConfigValue.class::cast)
                            .flatMap(stored -> StreamConfigChange.refusedChange(stored.config(),
                                                                                config))
                            .isEmpty();
        }

        /// A stream may be destroyed in any state.
        @Override
        public boolean admitsRemoval() {
            return true;
        }

        /// Every config is a legal first write, so a restore needs no exception.
        @Override
        public Option<Cause> restoreRefusal() {
            return Option.none();
        }

        public static StreamConfigValue streamConfigValue(StreamConfig config) {
            return new StreamConfigValue(config, System.currentTimeMillis());
        }

        public static StreamConfigValue streamConfigValue(StreamConfig config, long createdAt) {
            return new StreamConfigValue(config, createdAt);
        }
    }

    record DhtPartitionOwnershipValue(NodeId ownerNodeId,
                                      String ownerCommunityId,
                                      Epoch ownerEpoch,
                                      long ownershipTerm,
                                      HlcTimestamp transferredAt) implements AetherValue, EpochBearing<Epoch> {
        /// Ownership fence (#345 piece 1a): the owner's `ownerEpoch` is the fencing token, so the
        /// Rabia applier rejects a deposed owner's strictly-older-epoch ownership write. The writer
        /// (`BootstrapModule.buildCorePartitionCommand`) couples `ownerEpoch.localCounter ==
        /// ownershipTerm` (#345 DHT parity), so a stale-owner takeover advances the `ownerEpoch` (via
        /// the bumped `ownershipTerm` local counter) and STRICTLY dominates the deposed owner's epoch —
        /// even within the same generation term, closing the same-term-takeover fence gap.
        @Override
        public Epoch fenceEpoch() {
            return ownerEpoch;
        }

        public DhtPartitionOwnershipValue {
            if (ownerCommunityId == null) {
                ownerCommunityId = "";
            }

            if (ownerEpoch == null) {
                ownerEpoch = Epoch.ZERO;
            }

            if (transferredAt == null) {
                transferredAt = HlcTimestamp.ZERO;
            }
        }

        public static DhtPartitionOwnershipValue dhtPartitionOwnershipValue(NodeId ownerNodeId,
                                                                            String ownerCommunityId,
                                                                            Epoch ownerEpoch,
                                                                            long ownershipTerm,
                                                                            HlcTimestamp transferredAt) {
            return new DhtPartitionOwnershipValue(ownerNodeId,
                                                  ownerCommunityId,
                                                  ownerEpoch,
                                                  ownershipTerm,
                                                  transferredAt);
        }
    }

    /// Per-`(stream, partition)` ownership record (#345 item 1d-i) — the stream-side mirror of
    /// [DhtPartitionOwnershipValue], and the first persisted slice of #265's reshuffle ring.
    /// Stream-partition ownership was previously pure HRW recomputed on the fly with no persisted
    /// record and no fencing token; this record gives the partition's owner an `ownerEpoch` that the
    /// leader advances on every owner change, so the append fence (1d-ii) can reject a deposed owner.
    ///
    /// There is no `ownerCommunityId` — streams have no community arc (that field is DHT-specific). The
    /// `ownerEpoch` is sourced from the committed generation epoch (`Epoch.epoch(incarnation, rabiaTerm, 0)`); the
    /// `ownershipTerm` is a monotonic per-partition takeover counter, bumped on each owner change.
    ///
    /// #1730: the record also carries the partition's committed in-sync replica set (`isr`, the owner included) and
    /// its change counter `isrVersion`. Owner and ISR live in ONE record so an election from the ISR and the ISR it
    /// leaves behind commit atomically. A CF ≥ 2 publish is acknowledged only once every ISR member holds it, and
    /// the ISR changes only through a guarded consensus write ([KVCommand.LeaderTransaction] whose mutation expects
    /// the exact current record) — never by a node's local view.
    ///
    /// `failoverRefused` (#1730, owner ruling): the leader found the owner dead and no ISR member live, so it elected
    /// nobody (unclean failover is off). Committing that verdict — instead of only computing it — makes the refusal a
    /// single committed TRANSITION: the guarded write that sets it (and the one that clears it, when an owner is
    /// elected or returns) is accepted exactly once, and its committer is the one node that announces it.
    record StreamPartitionOwnershipValue(NodeId owner,
                                         Epoch ownerEpoch,
                                         long ownershipTerm,
                                         HlcTimestamp transferredAt,
                                         List<NodeId> isr,
                                         long isrVersion,
                                         boolean failoverRefused,
                                         List<NodeId> fenced,
                                         long failoverRefusalSeq,
                                         List<EpochStart> epochStarts) implements AetherValue, EpochBearing<Epoch> {
        /// Most epoch starts one record keeps (#1730 phase 2). Beyond it the oldest are folded into the oldest one kept, never
        /// dropped (see `capped`), so the oldest kept start is a lower bound on every offset a later epoch re-assigned.
        public static final int EPOCH_STARTS_MAX = 16;
        /// Most members one record remembers as fenced. A member that left for good is never unfenced, so the list is
        /// bounded here: the oldest entry is forgotten first. A forgotten member is no longer fenced, so if it is still
        /// registered with the owner as caught up and invisible to the leader, the owner re-expands it and the leader
        /// fences it again. That fight is unreachable while the core has [#FENCED_MAX] or fewer members (the registry
        /// holds at most the replication factor, which never exceeds the core size) and perpetual beyond it.
        public static final int FENCED_MAX = 16;

        /// Whether `node` is named in this record's COMMITTED in-sync set: the set is real (`isrVersion > 0`, a record minted before
        /// #1730 carries only its owner) and contains `node`. Such a node holds every acknowledged record the set was
        /// acknowledging, which is what both promotion gates' bounded escape (#2080) and the divergent-peer relaxation rest on.
        public boolean committedIsrNames(NodeId node) {
            return isrVersion > 0 && isr.contains(node);
        }

        /// Ownership fence (#345 piece 1a): the owner's `ownerEpoch` is the fencing token, so the Rabia
        /// applier rejects a deposed owner's strictly-older-epoch ownership write for free (it fences
        /// ANY `EpochBearing` value). A stale-owner takeover at the same epoch (bumping only
        /// `ownershipTerm`) is accepted, mirroring `DhtPartitionOwnershipValue`.
        @Override
        public Epoch fenceEpoch() {
            return ownerEpoch;
        }

        /// A record with no refusal yet counted (`failoverRefusalSeq` 0) and the given epoch starts.
        public StreamPartitionOwnershipValue(NodeId owner,
                                             Epoch ownerEpoch,
                                             long ownershipTerm,
                                             HlcTimestamp transferredAt,
                                             List<NodeId> isr,
                                             long isrVersion,
                                             boolean failoverRefused,
                                             List<NodeId> fenced,
                                             List<EpochStart> epochStarts) {
            this(owner,
                 ownerEpoch,
                 ownershipTerm,
                 transferredAt,
                 isr,
                 isrVersion,
                 failoverRefused,
                 fenced,
                 0L,
                 epochStarts);
        }

        public StreamPartitionOwnershipValue {
            if (ownerEpoch == null) {
                ownerEpoch = Epoch.ZERO;
            }

            if (transferredAt == null) {
                transferredAt = HlcTimestamp.ZERO;
            }

            isr = isr == null || isr.isEmpty()
                  ? List.of(owner)
                  : List.copyOf(isr);
            fenced = fenced == null
                     ? List.of()
                     : List.copyOf(fenced.size() > FENCED_MAX
                                   ? fenced.subList(fenced.size() - FENCED_MAX, fenced.size())
                                   : fenced);
            epochStarts = epochStarts == null
                          ? List.of()
                          : capped(epochStarts);
        }

        /// The newest [#EPOCH_STARTS_MAX] starts. The starts it drops are folded, not forgotten: the oldest kept start takes the
        /// LOWEST offset of the dropped ones, so it stays a lower bound of every offset that a later epoch may have re-assigned
        /// for a consumer older than it (`EpochValidation` resumes such a consumer at it: it may redeliver, it never skips).
        /// Starts increase in offset, so the lowest dropped one is the oldest. What the folded entry still asserts EXACTLY is
        /// that the OLDEST DROPPED epoch (`coversFrom`) began at its offset; its own epoch did not (see [EpochStart#provesAfter]).
        private static List<EpochStart> capped(List<EpochStart> starts) {
            if (starts.size() <= EPOCH_STARTS_MAX) {
                return List.copyOf(starts);
            }

            var dropped = starts.size() - EPOCH_STARTS_MAX;
            var kept = new ArrayList<>(starts.subList(dropped, starts.size()));
            var oldest = kept.getFirst();
            var lowest = starts.getFirst();

            kept.set(0,
                     new EpochStart(oldest.epoch(),
                                    Math.min(oldest.startOffset(), lowest.startOffset()),
                                    lowest.coversFrom(),
                                    oldest.owner()));

            return List.copyOf(kept);
        }

        /// A record whose ISR is the owner alone: the shape of every record written before #1730, and of a
        /// partition whose other replicas have not joined yet.
        public static StreamPartitionOwnershipValue streamPartitionOwnershipValue(NodeId owner,
                                                                                  Epoch ownerEpoch,
                                                                                  long ownershipTerm,
                                                                                  HlcTimestamp transferredAt) {
            return new StreamPartitionOwnershipValue(owner,
                                                     ownerEpoch,
                                                     ownershipTerm,
                                                     transferredAt,
                                                     List.of(owner),
                                                     0L,
                                                     false,
                                                     List.of(),
                                                     0L,
                                                     List.of());
        }

        public static StreamPartitionOwnershipValue streamPartitionOwnershipValue(NodeId owner,
                                                                                  Epoch ownerEpoch,
                                                                                  long ownershipTerm,
                                                                                  HlcTimestamp transferredAt,
                                                                                  List<NodeId> isr,
                                                                                  long isrVersion) {
            return new StreamPartitionOwnershipValue(owner,
                                                     ownerEpoch,
                                                     ownershipTerm,
                                                     transferredAt,
                                                     isr,
                                                     isrVersion,
                                                     false,
                                                     List.of(),
                                                     0L,
                                                     List.of());
        }

        /// A record with ISR `isr` and fenced set `fenced` (#1883).
        public static StreamPartitionOwnershipValue streamPartitionOwnershipValue(NodeId owner,
                                                                                  Epoch ownerEpoch,
                                                                                  long ownershipTerm,
                                                                                  HlcTimestamp transferredAt,
                                                                                  List<NodeId> isr,
                                                                                  long isrVersion,
                                                                                  List<NodeId> fenced) {
            return new StreamPartitionOwnershipValue(owner,
                                                     ownerEpoch,
                                                     ownershipTerm,
                                                     transferredAt,
                                                     isr,
                                                     isrVersion,
                                                     false,
                                                     fenced,
                                                     0L,
                                                     List.of());
        }

        /// A record with ISR `isr`, fenced set `fenced` and the epoch starts `epochStarts` the new owner inherits (#1730 phase 2):
        /// a failover bumps the epoch but keeps the history of the earlier ones, so a consumer asleep across it is still checked.
        public static StreamPartitionOwnershipValue streamPartitionOwnershipValue(NodeId owner,
                                                                                  Epoch ownerEpoch,
                                                                                  long ownershipTerm,
                                                                                  HlcTimestamp transferredAt,
                                                                                  List<NodeId> isr,
                                                                                  long isrVersion,
                                                                                  List<NodeId> fenced,
                                                                                  List<EpochStart> epochStarts) {
            return new StreamPartitionOwnershipValue(owner,
                                                     ownerEpoch,
                                                     ownershipTerm,
                                                     transferredAt,
                                                     isr,
                                                     isrVersion,
                                                     false,
                                                     fenced,
                                                     0L,
                                                     epochStarts);
        }

        /// The same ownership with ISR `isr`, one ISR change later.
        public StreamPartitionOwnershipValue withIsr(List<NodeId> isr) {
            return new StreamPartitionOwnershipValue(owner,
                                                     ownerEpoch,
                                                     ownershipTerm,
                                                     transferredAt,
                                                     isr,
                                                     isrVersion + 1,
                                                     failoverRefused,
                                                     fenced,
                                                     failoverRefusalSeq,
                                                     epochStarts);
        }

        /// The same ownership with ISR `isr` and fenced set `fenced`, one ISR change later (#1883). `fenced` is the set of
        /// members the leader removed from the ISR because its own liveness view does not list them; the owner never
        /// expands a fenced member, so the two writers read ONE liveness input. Bounded by [#FENCED_MAX] at construction, newest kept.
        public StreamPartitionOwnershipValue withIsrAndFenced(List<NodeId> isr, List<NodeId> fenced) {
            return new StreamPartitionOwnershipValue(owner,
                                                     ownerEpoch,
                                                     ownershipTerm,
                                                     transferredAt,
                                                     isr,
                                                     isrVersion + 1,
                                                     failoverRefused,
                                                     fenced,
                                                     failoverRefusalSeq,
                                                     epochStarts);
        }

        /// The same ownership and ISR with the failover verdict `refused`. Each transition INTO refused counts one more
        /// in `failoverRefusalSeq` WITHIN AN OWNERSHIP TERM (a move mints a fresh record, so the count restarts at 0 and the
        /// raised term keeps ids distinct), committed with the flag, so every genuine refusal of a partition is a distinct event
        /// (a refusal that resolves by the owner returning and recurs changes nothing else in the record).
        public StreamPartitionOwnershipValue withFailoverRefused(boolean refused) {
            return new StreamPartitionOwnershipValue(owner,
                                                     ownerEpoch,
                                                     ownershipTerm,
                                                     transferredAt,
                                                     isr,
                                                     isrVersion,
                                                     refused,
                                                     fenced,
                                                     refused && !failoverRefused
                                                     ? failoverRefusalSeq + 1
                                                     : failoverRefusalSeq,
                                                     epochStarts);
        }

        /// The start of the newest epoch this record names, if any.
        public Option<EpochStart> lastEpochStart() {
            return Option.from(epochStarts.stream().reduce((_, later) -> later));
        }

        /// The same record with the owner of `ownerEpoch` recorded as beginning to write at `startOffset` (#1730 phase 2).
        /// Recording the epoch that is already the newest start changes nothing. The start names this record's `owner`
        /// (#2981 step 3, design §2.3 B1): the lineage write is guarded on the exact current record, so the record being
        /// written names the activating owner, which a later owner's move fence probes.
        public StreamPartitionOwnershipValue withEpochStart(long startOffset) {
            var next = EpochStart.epochStart(ownerEpoch, startOffset, Option.some(owner));

            return lastEpochStart().filter(next::equals)
                                 .isPresent()
                   ? this
                   : withStarts(append(epochStarts, next));
        }

        /// The same owner after its ring restarted (no WAL, or a rebuilt ring): a new epoch one ownership term later,
        /// beginning at `startOffset` (#1730 phase 2, KIP-320). A consumer holding the old epoch is then checked against
        /// this start instead of being served the re-assigned offsets as if nothing happened.
        public StreamPartitionOwnershipValue restarted(long startOffset, HlcTimestamp at) {
            var term = ownershipTerm + 1L;
            var epoch = ownerEpoch.withCounter(term);

            return new StreamPartitionOwnershipValue(owner,
                                                     epoch,
                                                     term,
                                                     at,
                                                     isr,
                                                     isrVersion + 1,
                                                     failoverRefused,
                                                     fenced,
                                                     failoverRefusalSeq,
                                                     append(epochStarts,
                                                            EpochStart.epochStart(epoch, startOffset, Option.some(owner))));
        }

        private StreamPartitionOwnershipValue withStarts(List<EpochStart> starts) {
            return new StreamPartitionOwnershipValue(owner,
                                                     ownerEpoch,
                                                     ownershipTerm,
                                                     transferredAt,
                                                     isr,
                                                     isrVersion + 1,
                                                     failoverRefused,
                                                     fenced,
                                                     failoverRefusalSeq,
                                                     starts);
        }

        /// `next` appended after the starts it does not supersede: an epoch that begins at or below an earlier start re-assigns
        /// those offsets (a restart that lost its tail, a failover to a shorter copy, a re-created stream beginning at 0), so the
        /// earlier starts at or above it describe records that no longer exist and are dropped. Verdicts for a consumer older
        /// than `next` are unchanged (it is judged against the first start that follows its epoch, which is `next` or an earlier
        /// one that `next` supersedes); only a consumer older than EVERY kept start can tell a new life from an old one.
        private static List<EpochStart> append(List<EpochStart> starts, EpochStart next) {
            var all = new ArrayList<>(starts.stream().filter(start -> start.startOffset() < next.startOffset()).toList());

            all.add(next);

            return all;
        }
    }

    /// Per-`(stream, partition)` state of one partition's life (#3303): the row the split's elect, re-mint, close and release
    /// transitions read and write.
    ///
    /// `incarnation` is the incarnation of the committed stream configuration; `generation` counts the partition's lives (1 at
    /// the first write) and `lifeStart` is the offset the current life begins at. `state` is [PartitionState#OPEN] until the
    /// close records `lastOffset` ([PartitionState#CLOSED]; `lastOffset` is empty while open) and the release ends the partition
    /// ([PartitionState#RELEASED]); the row is kept after release while the stream lives. `election` is set by the leader's
    /// elect transaction and cleared by the elected node's re-mint. `parents` and `children` name the partitions this one split
    /// from and into.
    ///
    /// `activationGeneration` is the LAST component and is dormant: no writer sets a non-zero value yet. It is part of the value's
    /// shape from the value's first wire line, so the step that starts writing it needs no wire bump. There is one factory and no
    /// overload that defaults the component, and every copy method passes it through, so a write derived from the committed row
    /// cannot drop it.
    ///
    /// Construction: no validation beyond non-null lists; writers own their invariants.
    ///
    /// @param incarnation          incarnation of the committed stream configuration
    /// @param generation           the partition's life counter, 1 at the first write
    /// @param lifeStart            offset the current life begins at
    /// @param state                where the partition stands
    /// @param firstOffset          first offset of the partition
    /// @param lastOffset           the cut offset, recorded by the close; empty while open
    /// @param election             the committed election, until the elected node's re-mint clears it
    /// @param parents              the partitions this one split from
    /// @param children             the partitions this one split into
    /// @param activationGeneration dormant; passed through by every copy method
    record StreamPartitionStateValue(long incarnation,
                                     long generation,
                                     long lifeStart,
                                     PartitionState state,
                                     long firstOffset,
                                     Option<Long> lastOffset,
                                     Option<Election> election,
                                     List<Integer> parents,
                                     List<Integer> children,
                                     long activationGeneration) implements AetherValue {
        public StreamPartitionStateValue {
            parents = List.copyOf(parents);
            children = List.copyOf(children);
        }

        public static StreamPartitionStateValue streamPartitionStateValue(long incarnation,
                                                                          long generation,
                                                                          long lifeStart,
                                                                          PartitionState state,
                                                                          long firstOffset,
                                                                          Option<Long> lastOffset,
                                                                          Option<Election> election,
                                                                          List<Integer> parents,
                                                                          List<Integer> children,
                                                                          long activationGeneration) {
            return new StreamPartitionStateValue(incarnation,
                                                 generation,
                                                 lifeStart,
                                                 state,
                                                 firstOffset,
                                                 lastOffset,
                                                 election,
                                                 parents,
                                                 children,
                                                 activationGeneration);
        }

        /// The same row with election `election` (empty clears it).
        public StreamPartitionStateValue withElection(Option<Election> election) {
            return new StreamPartitionStateValue(incarnation,
                                                 generation,
                                                 lifeStart,
                                                 state,
                                                 firstOffset,
                                                 lastOffset,
                                                 election,
                                                 parents,
                                                 children,
                                                 activationGeneration());
        }

        /// The same row closed at `lastOffset`: [PartitionState#CLOSED], the election carried.
        public StreamPartitionStateValue closed(long lastOffset) {
            return new StreamPartitionStateValue(incarnation,
                                                 generation,
                                                 lifeStart,
                                                 PartitionState.CLOSED,
                                                 firstOffset,
                                                 some(lastOffset),
                                                 election,
                                                 parents,
                                                 children,
                                                 activationGeneration());
        }

        /// The same row released: [PartitionState#RELEASED], every other component carried.
        public StreamPartitionStateValue released() {
            return new StreamPartitionStateValue(incarnation,
                                                 generation,
                                                 lifeStart,
                                                 PartitionState.RELEASED,
                                                 firstOffset,
                                                 lastOffset,
                                                 election,
                                                 parents,
                                                 children,
                                                 activationGeneration());
        }

        /// The next life of the same partition, beginning at `lifeStart`: one generation later, with no election; `state`,
        /// `lastOffset`, `parents` and `children` are carried (a new life keeps state, parents and children).
        public StreamPartitionStateValue newLife(long lifeStart) {
            return new StreamPartitionStateValue(incarnation,
                                                 generation + 1,
                                                 lifeStart,
                                                 state,
                                                 firstOffset,
                                                 lastOffset,
                                                 none(),
                                                 parents,
                                                 children,
                                                 activationGeneration());
        }

        /// Where a partition stands in its lifecycle.
        @Codec
        public enum PartitionState {
            OPEN,
            CLOSED,
            RELEASED,
            UNKNOWN
        }

        /// A committed election: the epoch the leader minted, the elected node, whether the election loses entity state, and
        /// the in-sync set the partition had before it.
        ///
        /// @param epoch      the epoch the elect transaction minted
        /// @param node       the elected node
        /// @param entityLoss whether the election loses entity state
        /// @param isr        the in-sync set before the election
        @Codec
        public record Election(Epoch epoch, NodeId node, boolean entityLoss, List<NodeId> isr) {
            public Election {
                isr = List.copyOf(isr);
            }

            public static Election election(Epoch epoch, NodeId node, boolean entityLoss, List<NodeId> isr) {
                return new Election(epoch, node, entityLoss, isr);
            }
        }
    }

    /// One owner epoch of a stream partition and the offset its owner began writing at (#1730 phase 2, Kafka's leader
    /// epoch start offset). `StreamPartitionOwnershipValue#epochStarts` lists the newest ones, oldest first: a consumer that
    /// read under an older epoch is valid only while its cursor does not pass the start of the epoch that followed.
    ///
    /// `coversFrom` is the OLDEST epoch this entry stands for: its own epoch unless the record's cap folded older starts into it,
    /// in which case the oldest dropped epoch, the one that really began at `startOffset` (a re-fold keeps the older). So an
    /// entry proves "every epoch from `coversFrom` to `epoch` began at or above `startOffset`, and `coversFrom` began AT it",
    /// and a loss from `startOffset` is proven for a consumer only when `coversFrom` is later than the consumer's epoch.
    /// A null or [Epoch#ZERO] `coversFrom` means "unfolded" and is read as the entry's own epoch ([#epochStart], and a
    /// value that carries no fold). The substitution is deliberate and is pinned by a round trip through the node codec in
    /// which a FOLDED entry's `coversFrom` must come back unchanged (`EpochStartCodecTest`), so a codec that dropped the field
    /// would not hide behind it.
    ///
    /// `owner` (#2981 step 3, design §2.3 B1) is the node whose lineage write recorded this start: the owner of `epoch` (of the
    /// kept epoch for a folded entry). A later owner's move fence probes the owner of the newest start older than its own
    /// epoch. Empty means unknown (an entry recorded before the field existed), and the fence then waits the full deadline.
    /// There is no constructor or factory without it, so no construction site can default it silently; it joins equality,
    /// which the exact-record lineage guard compares.
    @Codec
    record EpochStart(Epoch epoch, long startOffset, Epoch coversFrom, Option<NodeId> owner) {
        public EpochStart {
            coversFrom = coversFrom == null || coversFrom.equals(Epoch.ZERO)
                         ? epoch
                         : coversFrom;
        }

        /// An unfolded start of `epoch` at `startOffset`, recorded by `owner`.
        public static EpochStart epochStart(Epoch epoch, long startOffset, Option<NodeId> owner) {
            return new EpochStart(epoch, startOffset, epoch, owner);
        }

        /// Whether this entry proves that an epoch AFTER `consumerEpoch` began at [#startOffset()]: it stands for no epoch the
        /// consumer itself read under.
        public boolean provesAfter(Epoch consumerEpoch) {
            return coversFrom.compareTo(consumerEpoch) > 0;
        }
    }

    @Codec
    enum SpokesmanStatus {
        ASSIGNED,
        ACTIVE,
        FAILED,
        /// Wire sentinel (#964): an ordinal this node cannot name decodes here instead of throwing.
        /// Never ACTIVE, so a spokesman whose status cannot be read is not treated as serving.
        /// Must stay LAST -- a new constant appended after it, or inserted before it, is read as
        /// UNKNOWN by an older node either way.
        UNKNOWN
    }

    /// Desired-state community record (worker-membership-spec §2 line 78): the leader-authored
    /// target for a committed [AetherKey.CommunityKey]. `state` is the per-community FSM state
    /// (leader-evaluated, §3.3). `dissolvedAt` is present only once the community reaches the
    /// `DISSOLVED` terminal fact; absent (`none()`) for every live state.
    ///
    /// Mirrors [DhtPartitionOwnershipValue] for optional-field canonicalization: empty Option /
    /// empty string are the canonical "absent" forms, normalized in the compact constructor so a
    /// `null` from a wire/codec edge collapses to the same value (and the same `equals`).
    /// One bounded, durable movement at a time per community. A created node retains its identity
    /// across leader changes; an ambiguous create is never retried with a new identity.
    record CapacityLedgerValue(int allocated, long version, boolean inventoryComplete) implements AetherValue, VersionFenced, org.pragmatica.cluster.state.kvstore.LeaderAuthorized {
        @Override
        public long fenceVersion() {
            return version;
        }
    }

    /// The capacity one node holds. `instanceId` is the provider's id of the machine observed for the node (#2146), present from the first
    /// observation on: an OBSERVED reservation is released only when the provider's read of that id says the machine is gone. Absent while
    /// the create is unconfirmed, and for a node the operator started.
    ///
    /// `admission` says whether the node was ever admitted to work. [TransitionFenced]: the store judges every replacement against the COMMITTED
    /// value by [AdmissionState#canBecome], so ADMITTED and DELETING exclude each other whichever leader proposes them.
    record CapacityReservationValue(String sourceName,
                                    String sourceBinding,
                                    String intendedRole,
                                    CapacityReservationPhase phase,
                                    Option<String> instanceId,
                                    AdmissionState admission) implements AetherValue, LeaderAuthorized, TransitionFenced {
        /// A reservation whose admission is not recorded.
        public CapacityReservationValue(String sourceName,
                                        String sourceBinding,
                                        String intendedRole,
                                        CapacityReservationPhase phase,
                                        Option<String> instanceId) {
            this(sourceName, sourceBinding, intendedRole, phase, instanceId, AdmissionState.UNKNOWN);
        }

        /// A reservation with no observed instance, whose admission is not recorded.
        public CapacityReservationValue(String sourceName,
                                        String sourceBinding,
                                        String intendedRole,
                                        CapacityReservationPhase phase) {
            this(sourceName, sourceBinding, intendedRole, phase, Option.none());
        }

        /// The same reservation in another phase; the recorded instance and admission are kept.
        public CapacityReservationValue withPhase(CapacityReservationPhase next) {
            return new CapacityReservationValue(sourceName, sourceBinding, intendedRole, next, instanceId, admission);
        }

        /// The same reservation with the provider's instance recorded.
        public CapacityReservationValue withInstanceId(String id) {
            return new CapacityReservationValue(sourceName,
                                                sourceBinding,
                                                intendedRole,
                                                phase,
                                                Option.some(id),
                                                admission);
        }

        /// The same reservation with another admission. Whether the step is legal is decided where it is committed ([#admitsFrom]).
        public CapacityReservationValue withAdmission(AdmissionState next) {
            return new CapacityReservationValue(sourceName, sourceBinding, intendedRole, phase, instanceId, next);
        }

        /// This reservation as the one of a machine being deleted; none when `requester` may not delete it. The requester is not part of the value, so
        /// the store cannot tell the two apart: a mutation built from this one expects the value it was read from, which makes the answer hold at commit.
        public Option<CapacityReservationValue> deleting(DeletionRequester requester) {
            return Option.some(withAdmission(AdmissionState.DELETING)).filter(_ -> admission.isDeletableBy(requester));
        }

        /// A first write records a node that is not admitted, is admitted, or whose admission is not known; every other state is reached by a step.
        @Override
        public boolean admitsFrom(Option<Object> committed) {
            return committed.fold(admission::isFirst, this::follows);
        }

        private boolean follows(Object committed) {
            return committed instanceof CapacityReservationValue before && before.admission.canBecome(admission);
        }

        /// Always: a reservation is released when its machine is gone, whatever its admission.
        @Override
        public boolean admitsRemoval() {
            return true;
        }

        /// None: every admission is a state a committed reservation can be in, UNKNOWN included.
        @Override
        public Option<Cause> restoreRefusal() {
            return Option.none();
        }
    }

    /// Whether the node of a capacity reservation was admitted to work, and what became of it.
    @Codec
    enum AdmissionState {
        /// The machine was asked for; the node was never given work or a vote.
        NOT_ADMITTED,
        /// The leader saw the node and let it take work.
        ADMITTED,
        /// The node was admitted and its drain completed.
        DRAINED,
        /// The machine stays until an operator decides.
        KEPT,
        /// The machine is being deleted. Final.
        DELETING,
        /// Not recorded: a reservation built from the provider's inventory, and the wire sentinel required of every `@Codec` enum. Never read as
        /// NOT_ADMITTED. Must stay LAST.
        UNKNOWN;
        /// Whether a reservation in this state may be replaced by one in `next`. No state is entered from DELETING, and NOT_ADMITTED and UNKNOWN are
        /// entered from no other state.
        public boolean canBecome(AdmissionState next) {
            return next == this || switch (next) {
                case ADMITTED -> this == NOT_ADMITTED || this == UNKNOWN;
                case DRAINED -> this == ADMITTED || this == UNKNOWN;
                case KEPT, DELETING -> this != DELETING;
                case NOT_ADMITTED, UNKNOWN -> false;
            };
        }
        /// Whether a node whose reservation is in this state may be given work or a vote.
        public boolean takesWork() {
            return this != NOT_ADMITTED && this != DELETING;
        }
        /// An operator may delete in any state; the leader on its own only a machine that never worked or finished its drain.
        public boolean isDeletableBy(DeletionRequester requester) {
            return switch (requester) {
                case OPERATOR -> true;
                case AUTOMATIC -> this == NOT_ADMITTED || this == DRAINED;
            };
        }
        private boolean isFirst() {
            return this == NOT_ADMITTED || this == ADMITTED || this == UNKNOWN;
        }
    }

    /// Who asks for the deletion of a machine. Not part of any committed value.
    enum DeletionRequester {
        OPERATOR,
        AUTOMATIC
    }

    /// #2062: the admission marker of an EXTERNAL node's capacity reservation. A node that joins while its reservation is present bumps the marker; a release of
    /// the reservation is committed only against the marker value it read (a read witness), so a release that began before the join cannot commit after it.
    /// It is a separate value because it outlives the reservation: a release deletes the reservation, and a join after it still reads the marker.
    /// `released` is the EXTERNAL reservation the last release of the node deleted, written by the release itself in the same transaction: a node that joins
    /// when its reservation is already gone (whichever leader released it, however long before) is admitted again from it.
    /// `supersededBy` is the retirement tombstone: the node was retired by a replacement (the id of the node that replaced it), so its identity is SUPERSEDED. A
    /// join of a superseded id is refused and the node evicted, never admitted again: that would add a core beside its replacement.
    record CapacityAdmissionValue(long admissions,
                                  Option<CapacityReservationValue> released,
                                  Option<String> supersededBy) implements AetherValue, org.pragmatica.cluster.state.kvstore.LeaderAuthorized {
        public CapacityAdmissionValue(long admissions) {
            this(admissions, Option.none(), Option.none());
        }

        public CapacityAdmissionValue(long admissions, Option<CapacityReservationValue> released) {
            this(admissions, released, Option.none());
        }
    }

    @Codec
    enum CapacityReservationPhase {
        DISPATCHED,
        OBSERVED,
        RELEASED,
        UNKNOWN
    }

    /// #1543: `replacement` is the fresh-id node taking over from the key's original. Leader-committed;
    /// `phaseDeadlineMs` bounds the current phase so every replacement ends in a terminal phase.
    ///
    /// Part E drives it: `source` is the original's provisioning source (`""` when the original had none),
    /// `targetVersion` the version the replacement must run before the swap is kept (`""` = no version gate),
    /// `mode` is `CTM` (the leader provisions the replacement) or `EXTERNAL` (the operator starts the chosen id),
    /// `attempt` counts re-entries of the current phase, `reason` carries why a phase ended badly (`""` otherwise) and
    /// `epoch` is bumped on every committed transition so a stale writer's compare-and-set cannot land.
    record NodeReplacementValue(NodeId replacement,
                                String role,
                                NodeReplacementPhase phase,
                                long phaseDeadlineMs,
                                String source,
                                String targetVersion,
                                String mode,
                                int attempt,
                                String reason,
                                long epoch) implements AetherValue, org.pragmatica.cluster.state.kvstore.LeaderAuthorized {
        public static final String MODE_CTM = "CTM";
        public static final String MODE_EXTERNAL = "EXTERNAL";

        /// The record as part D pins it: no source, no version gate, CTM mode, first attempt, no reason, epoch 0.
        public NodeReplacementValue(NodeId replacement, String role, NodeReplacementPhase phase, long phaseDeadlineMs) {
            this(replacement, role, phase, phaseDeadlineMs, "", "", MODE_CTM, 0, "", 0L);
        }

        /// The same record with its source resolved to `name` and nothing else changed (#1543 F2: a record created with no source gets the
        /// config's sole declaring source committed once; every later effect and every later leader reads it).
        public NodeReplacementValue withSource(String name) {
            return new NodeReplacementValue(replacement,
                                            role,
                                            phase,
                                            phaseDeadlineMs,
                                            name,
                                            targetVersion,
                                            mode,
                                            attempt,
                                            reason,
                                            epoch);
        }

        /// The same record with `why` as its reason and nothing else changed (the epoch stays: it is the same decision, said more fully).
        public NodeReplacementValue withReason(String why) {
            return new NodeReplacementValue(replacement,
                                            role,
                                            phase,
                                            phaseDeadlineMs,
                                            source,
                                            targetVersion,
                                            mode,
                                            attempt,
                                            why,
                                            epoch);
        }

        /// The same record in `next` phase with its own deadline, the epoch advanced and `reason` set. `attempt` counts how often
        /// the SAME phase was committed again (a marker such as join-overdue or drain-blocked); a new phase starts at 0.
        public NodeReplacementValue advanced(NodeReplacementPhase next, long deadlineMs, String why) {
            return new NodeReplacementValue(replacement,
                                            role,
                                            next,
                                            deadlineMs,
                                            source,
                                            targetVersion,
                                            mode,
                                            next == phase
                                            ? attempt + 1
                                            : 0,
                                            why,
                                            epoch + 1);
        }
    }

    /// #2062: why the termination of a retired node's instance is not confirmed (`cause`), and whether the provider ever listed the instance
    /// (`seen`): only for a node it listed does a later empty listing mean "gone", so a new leader re-checking the mark keeps that memory. `absent`
    /// is set when a listing SUCCEEDED and did not contain the instance: no listing can ever confirm such a mark, so it is not re-checked. A listing
    /// that FAILED proves nothing, and a mark that only ever met failures keeps `absent` false and keeps being re-checked.
    record UnconfirmedTerminationValue(String cause, boolean seen, boolean absent) implements AetherValue, org.pragmatica.cluster.state.kvstore.LeaderAuthorized {}

    /// #2834: an open leader-local warning of the cluster FSM, keyed by `FsmWarningKey(code, subject)`. `members` are the parts of a
    /// subject that covers several instances (a stray's condemned nodes, a schema hold's held nodes with their hold signature), keyed by
    /// node id; empty for a single-instance subject. Held sorted by node id: every node encodes the same bytes.
    ///
    /// #3274: `open` is the fold of the members: some member held (a single-instance subject: the warning held). `message` is the text
    /// of the transition the row records: the opener's message on an open row, the recovery's on a closed one. A close writes `open`
    /// false, no members and the recovery text; no row is ever removed. The writer's stamp (`writerNode`, `writerProcess`,
    /// `writerIncarnation`) names the leader incarnation that wrote the row: a reader tells its own rows from an earlier self's and from
    /// another node's by it (`Warnings`, rule O). Flat components, so no new wire tag: `ProcessIncarnation` is pinned already.
    ///
    /// #3274: `revision` grows with every write of the key, so a written row never equals an earlier one: a stale transaction whose CAS
    /// expects the earlier value cannot commit after it.
    record FsmWarningValue(Map<String, String> members,
                           boolean open,
                           String message,
                           long revision,
                           NodeId writerNode,
                           ProcessIncarnation writerProcess,
                           long writerIncarnation) implements AetherValue, org.pragmatica.cluster.state.kvstore.LeaderAuthorized {
        public FsmWarningValue {
            members = Collections.unmodifiableSortedMap(new TreeMap<>(members));
        }

        public static FsmWarningValue fsmWarningValue(Map<String, String> members,
                                                      boolean open,
                                                      String message,
                                                      long revision,
                                                      NodeId writerNode,
                                                      ProcessIncarnation writerProcess,
                                                      long writerIncarnation) {
            return new FsmWarningValue(members, open, message, revision, writerNode, writerProcess, writerIncarnation);
        }

        /// The row's content without its revision and writer: two rows saying the same thing compare equal (`Warnings.same`).
        public boolean sameContent(FsmWarningValue other) {
            return open == other.open
                   && members.equals(other.members)
                   && message.equals(other.message);
        }
    }

    /// #1543 replacement steps. `DONE` and `ROLLED_BACK` are terminal and inert; `FAILED_KEPT_BOTH` is terminal
    /// and keeps both nodes until an operator settles it. `REVERTING` gives the replacement up (a failed worker canary, or an
    /// operator's roll-back) and terminates it once the original serves alone. It never swaps a core original back into the
    /// electorate (C-RV-2): a core revert exists only before the original's removal, and a removed VoterId never returns
    /// (rabia.md:434), so a core `REVERTING` whose original holds no seat is refused back to `FAILED_KEPT_BOTH`.
    @Codec
    enum NodeReplacementPhase {
        PROVISIONING,
        JOINING,
        SWAPPING,
        CANARY,
        DRAINING_OLD,
        RETIRING_OLD,
        DONE,
        ROLLED_BACK,
        FAILED_KEPT_BOTH,
        REVERTING,
        UNKNOWN
    }

    /// #1543 part F: the rolling-upgrade run. `order` lists the ORIGINAL nodes to replace (cores with the leader last, then
    /// workers); `index` is how many are done; `inFlight` is the original whose replacement is running (`""` = none). A node
    /// replaced during the run leaves the cluster under its old id, so the list is of ids that disappear: progress is the index plus
    /// the replacement records, and a node is skipped once it is gone or already reports the target version. `stop` is an operator's
    /// request that takes effect when the replacement in flight reaches a terminal state, never mid-phase. `epoch` is bumped on every
    /// committed transition.
    record UpgradeRunValue(String targetVersion,
                           List<NodeId> order,
                           int index,
                           String inFlight,
                           UpgradeRunState state,
                           UpgradeStop stop,
                           String reason,
                           long startedAtMs,
                           long updatedAtMs,
                           long epoch) implements AetherValue, org.pragmatica.cluster.state.kvstore.LeaderAuthorized {
        public UpgradeRunValue {
            order = List.copyOf(order);
        }

        public UpgradeRunValue with(int newIndex,
                                    String newInFlight,
                                    UpgradeRunState newState,
                                    UpgradeStop newStop,
                                    String newReason,
                                    long now) {
            return new UpgradeRunValue(targetVersion,
                                       order,
                                       newIndex,
                                       newInFlight,
                                       newState,
                                       newStop,
                                       newReason,
                                       startedAtMs,
                                       now,
                                       epoch + 1);
        }

        public UpgradeRunValue withOrder(List<NodeId> newOrder, long now) {
            return new UpgradeRunValue(targetVersion,
                                       newOrder,
                                       index,
                                       inFlight,
                                       state,
                                       stop,
                                       reason,
                                       startedAtMs,
                                       now,
                                       epoch + 1);
        }

        public boolean live() {
            return state == UpgradeRunState.RUNNING || state == UpgradeRunState.PAUSED;
        }
    }

    /// A run is `RUNNING` (the reconciler advances it), `PAUSED` (needs an operator; resumable), or ended: `COMPLETED` (every node
    /// reports the target version) or `ABORTED`. `UNKNOWN` is the decode sentinel: inert, never advanced.
    @Codec
    enum UpgradeRunState {
        RUNNING,
        PAUSED,
        COMPLETED,
        ABORTED,
        UNKNOWN
    }

    /// An operator's pending request, applied when the replacement in flight is terminal. `UNKNOWN` (an ordinal this node does not
    /// have) is read as a PAUSE: automation stops rather than guess.
    @Codec
    enum UpgradeStop {
        NONE,
        PAUSE,
        ABORT,
        UNKNOWN
    }

    /// rc6 §4.2: one admitted workflow, keyed by `WorkflowRunKey(id)`. `stepIndex` is the step in hand; `attempts` counts the effects
    /// issued for THAT step and `effects` those of the whole run, against the kind's attempt and effect budgets (§4.4). `deadline`
    /// is the elapsed-time budget, fixed at admission. `issuedAt` is when the current step's effect was issued (`0` = not issued): a
    /// step with an issued effect is re-checked by its postcondition and re-issued only after the step's settle window (INV-05).
    /// `detail` carries the state's argument: the awaited postcondition (`WAITING`), the reason (`PAUSED`, `FAILED`) or the incident
    /// (`ESCALATED`). `conflictKeys` are the keys claimed at admission and released with the terminal commit. Every field lives in
    /// the committed record, so a new leader resets nothing (INV-06). `epoch` is bumped on every committed transition, so that a run
    /// that returns to a field-wise identical state is still a different value for the compare-and-set (no ABA).
    ///
    /// `issuedAt` and `deadline` are wall-clock milliseconds read by whichever node led at the time: the settle window and the
    /// elapsed-time budget hold modulo inter-node clock skew (D5). f2b's clock wiring must name the clock it uses.
    record WorkflowRunValue(String id,
                            String kind,
                            Map<String, String> params,
                            int stepIndex,
                            int attempts,
                            int effects,
                            long startedAt,
                            long deadline,
                            long issuedAt,
                            WorkflowState state,
                            String detail,
                            List<String> conflictKeys,
                            long epoch) implements AetherValue, org.pragmatica.cluster.state.kvstore.LeaderAuthorized {
        public WorkflowRunValue {
            params = Map.copyOf(params);
            conflictKeys = List.copyOf(conflictKeys);
        }

        /// A freshly admitted run: step 0, nothing issued.
        public static WorkflowRunValue admitted(String id,
                                                String kind,
                                                Map<String, String> params,
                                                List<String> conflictKeys,
                                                long now,
                                                long deadline) {
            return new WorkflowRunValue(id,
                                        kind,
                                        params,
                                        0,
                                        0,
                                        0,
                                        now,
                                        deadline,
                                        0L,
                                        WorkflowState.RUNNING,
                                        "",
                                        conflictKeys,
                                        0L);
        }

        /// The current step's effect is issued: one more attempt and one more effect, awaiting `postcondition`.
        public WorkflowRunValue issued(String postcondition, long now) {
            return new WorkflowRunValue(id,
                                        kind,
                                        params,
                                        stepIndex,
                                        attempts + 1,
                                        effects + 1,
                                        startedAt,
                                        deadline,
                                        now,
                                        WorkflowState.WAITING,
                                        carry(postcondition),
                                        conflictKeys,
                                        epoch + 1);
        }

        /// The current step's postcondition was observed: the next step, with nothing issued for it yet.
        public WorkflowRunValue advanced() {
            return new WorkflowRunValue(id,
                                        kind,
                                        params,
                                        stepIndex + 1,
                                        0,
                                        effects,
                                        startedAt,
                                        deadline,
                                        0L,
                                        WorkflowState.RUNNING,
                                        carry(""),
                                        conflictKeys,
                                        epoch + 1);
        }

        /// The same run in `newState`, with `newDetail` as the state's argument; counters and step untouched.
        public WorkflowRunValue in(WorkflowState newState, String newDetail) {
            return new WorkflowRunValue(id,
                                        kind,
                                        params,
                                        stepIndex,
                                        attempts,
                                        effects,
                                        startedAt,
                                        deadline,
                                        issuedAt,
                                        newState,
                                        newState == WorkflowState.ESCALATED
                                        ? ESCALATED_MARK + newDetail
                                        : carry(newDetail),
                                        conflictKeys,
                                        epoch + 1);
        }

        /// The `detail` prefix that marks a `FAILED` run as abandoned by an operator. The cause rides in the existing `detail` field,
        /// so the wire shape is unchanged (rc6 f2b N11, CTO ruling v2803c F3).
        public static final String ABANDONED_PREFIX = "abandoned:";

        /// The same run ended by an operator's abandon: `FAILED`, with `reason` after the [#ABANDONED_PREFIX] as the `detail`. Counters
        /// and step untouched.
        public WorkflowRunValue abandoned(String reason) {
            return in(WorkflowState.FAILED, ABANDONED_PREFIX + reason);
        }

        /// Whether this run is a `FAILED` run that an operator abandoned (its `detail` carries the [#ABANDONED_PREFIX] cause).
        public boolean isAbandoned() {
            return state == WorkflowState.FAILED && reason().startsWith(ABANDONED_PREFIX);
        }

        /// The leading `detail` marker that records, durably, that this run entered `ESCALATED`. It is set by the transition into
        /// `ESCALATED` and carried by every later transition (resume, issue, advance, a terminal commit), so a node that takes the
        /// events partition over can still tell an escalated run that ended from one that never escalated. It rides in the existing
        /// `detail` field, so the wire shape is unchanged (rc6 f2b fixD, CTO ruling v2803c). A marker followed by the plain detail:
        /// `ESCALATED_MARK + reason`. The marker is a control character, so it never starts an operator-written reason, and it composes
        /// with [#ABANDONED_PREFIX] because [#reason] strips it first.
        public static final String ESCALATED_MARK = "\u0001escalated\u0001";

        /// Whether this run has ever entered `ESCALATED` (its `detail` carries the [#ESCALATED_MARK]).
        public boolean wasEscalated() {
            return detail.startsWith(ESCALATED_MARK);
        }

        /// The `detail` without the [#ESCALATED_MARK]: the awaited postcondition, the reason or the incident, as the transition set it.
        public String reason() {
            return wasEscalated()
                   ? detail.substring(ESCALATED_MARK.length())
                   : detail;
        }

        private String carry(String plainDetail) {
            return wasEscalated()
                   ? ESCALATED_MARK + plainDetail
                   : plainDetail;
        }

        /// An operator's resume of a `PAUSED` or `ESCALATED` run: `RUNNING` again, with a fresh attempt budget for the step in hand
        /// and `newDeadline` as the elapsed-time budget. The effect budget stays spent, and an issued effect stays issued, so it is
        /// re-checked by its postcondition before anything is re-issued.
        public WorkflowRunValue resumed(long newDeadline) {
            return new WorkflowRunValue(id,
                                        kind,
                                        params,
                                        stepIndex,
                                        0,
                                        effects,
                                        startedAt,
                                        newDeadline,
                                        issuedAt,
                                        WorkflowState.RUNNING,
                                        carry(""),
                                        conflictKeys,
                                        epoch + 1);
        }

        /// Whether the reconciler advances this run: `RUNNING` or `WAITING`.
        public boolean active() {
            return state == WorkflowState.RUNNING || state == WorkflowState.WAITING;
        }

        /// Whether committing this run releases its claims: `DONE` or `FAILED`. `ESCALATED` keeps them, because an effect it issued
        /// may still be in flight and keeps its reservation until a postcondition or an operator resolves it (INV-05).
        public boolean releasesClaims() {
            return state == WorkflowState.DONE || state == WorkflowState.FAILED;
        }
    }

    /// rc6 §4.2. `RUNNING`: the reconciler acts. `WAITING`: an effect is issued and its postcondition (the run's `detail`) is
    /// awaited. `PAUSED`: an operator stopped it; resumable. `DONE`: the last step's postcondition was observed (INV-07). `FAILED`:
    /// a precondition can never hold, or an operator abandoned it. `ESCALATED`: a budget is exhausted; the incident is the `detail`.
    /// `UNKNOWN` is the decode sentinel: inert, never advanced, holds its claims.
    @Codec
    enum WorkflowState {
        RUNNING,
        WAITING,
        PAUSED,
        DONE,
        FAILED,
        ESCALATED,
        UNKNOWN
    }

    /// rc6 §4.3: the workflow holding a conflict key, keyed by `WorkflowClaimKey(conflictKey)`.
    record WorkflowClaimValue(String holderRunId) implements AetherValue, org.pragmatica.cluster.state.kvstore.LeaderAuthorized {}

    /// #1715: the highest ordinal reserved so far for one (source, role), keyed by `NodeIdHighWaterKey(source, role)`. A reservation advances
    /// it by `count` in one compare-and-set transaction BEFORE any VM is created, so a crash between reserve and provision leaves a gap in the
    /// ordinals and never a reuse. [LeaderAuthorized]: every write is a `LeaderTransaction` mutation expecting the value the leader read.
    record NodeIdHighWaterValue(int highWater) implements AetherValue, LeaderAuthorized {}

    /// A definitive no-create refusal. The operation itself is the exclusive recovery-probe token.
    record CommunityPlacementAvailabilityValue(String policyIdentity,
                                               String sourceBinding,
                                               NodeId refusedNode,
                                               long refusedAt,
                                               int attempts) implements AetherValue, org.pragmatica.cluster.state.kvstore.LeaderAuthorized {}

    record CommunityPlacementOperationValue(String operationId,
                                            String communityId,
                                            NodeId targetNode,
                                            String targetSource,
                                            Option<String> targetZone,
                                            String sourceBinding,
                                            Option<NodeId> previousNode,
                                            String previousSource,
                                            PlacementOperationPhase phase,
                                            org.pragmatica.cluster.state.kvstore.LeaderValue issuer,
                                            long startedAt,
                                            long phaseChangedAt,
                                            String detail) implements AetherValue, org.pragmatica.cluster.state.kvstore.LeaderAuthorized {
        public CommunityPlacementOperationValue withPhase(PlacementOperationPhase next,
                                                          org.pragmatica.cluster.state.kvstore.LeaderValue leader,
                                                          String reason) {
            return withPhase(next, leader, reason, System.currentTimeMillis());
        }

        /// As above, stamping `phaseChangedAt` with the caller's clock (epoch milliseconds, #1535) so the
        /// deadlines that compare against it read the same clock that wrote it.
        public CommunityPlacementOperationValue withPhase(PlacementOperationPhase next,
                                                          org.pragmatica.cluster.state.kvstore.LeaderValue leader,
                                                          String reason,
                                                          long changedAt) {
            return new CommunityPlacementOperationValue(operationId,
                                                        communityId,
                                                        targetNode,
                                                        targetSource,
                                                        targetZone,
                                                        sourceBinding,
                                                        previousNode,
                                                        previousSource,
                                                        next,
                                                        leader,
                                                        startedAt,
                                                        changedAt,
                                                        reason);
        }

        public CommunityPlacementOperationValue withIssuer(org.pragmatica.cluster.state.kvstore.LeaderValue leader) {
            return new CommunityPlacementOperationValue(operationId,
                                                        communityId,
                                                        targetNode,
                                                        targetSource,
                                                        targetZone,
                                                        sourceBinding,
                                                        previousNode,
                                                        previousSource,
                                                        phase,
                                                        leader,
                                                        startedAt,
                                                        phaseChangedAt,
                                                        detail);
        }

        public boolean active() {
            return phase != PlacementOperationPhase.COMPLETE;
        }
    }

    @Codec
    enum PlacementOperationPhase {
        RESERVED,
        CREATE_REQUESTED,
        AWAITING_READY,
        DRAIN_REQUESTED,
        DRAINED,
        TERMINATING,
        COMPLETE,
        CREATE_UNCERTAIN,
        DRAIN_UNCERTAIN,
        BLOCKED,
        READINESS_DELAYED,
        UNKNOWN
    }

    record NodePlacementValue(String sourceName, Option<String> observedZone, String providerInstanceId) implements AetherValue {}

    record CommunityValue(String sourceName,
                          String role,
                          int targetSize,
                          CommunityState state,
                          long createdAt,
                          Option<Long> dissolvedAt) implements AetherValue {
        public CommunityValue {
            if (sourceName == null) {
                sourceName = "";
            }

            if (role == null) {
                role = "";
            }

            if (state == null) {
                state = CommunityState.FORMING;
            }

            if (dissolvedAt == null) {
                dissolvedAt = Option.none();
            }
        }

        public static CommunityValue communityValue(String sourceName,
                                                    String role,
                                                    int targetSize,
                                                    CommunityState state,
                                                    long createdAt,
                                                    Option<Long> dissolvedAt) {
            return new CommunityValue(sourceName, role, targetSize, state, createdAt, dissolvedAt);
        }

        /// FORMING mint — the leader creating a fresh community (growth policy demands a new slot,
        /// §3.3): stamps `createdAt = now`, `state = FORMING`, `dissolvedAt = none()`.
        public static CommunityValue communityValue(String sourceName, String role, int targetSize) {
            return new CommunityValue(sourceName,
                                      role,
                                      targetSize,
                                      CommunityState.FORMING,
                                      System.currentTimeMillis(),
                                      none());
        }

        /// Per-community FSM transition (worker-membership-spec §3.3): the leader re-stamps only the
        /// `state` on an edge, preserving every other committed field. Mirrors
        /// [NodeArtifactValue#withState] — a copy via the canonical constructor.
        public CommunityValue withState(CommunityState newState) {
            return new CommunityValue(sourceName, role, targetSize, newState, createdAt, dissolvedAt);
        }

        /// The placement pass re-stamps only the `targetSize` when the committed policy changes it (#241), preserving every other field.
        public CommunityValue withTargetSize(int newTargetSize) {
            return new CommunityValue(sourceName, role, newTargetSize, state, createdAt, dissolvedAt);
        }
    }

    /// Canonical field order: `(spawnedAtMs, assignedNodeId, occupantEpoch, supersededNodeId)`.
    ///
    /// `spawnedAtMs` is the wall-clock instant (epoch millis) the slot's current FILLING/occupied
    /// generation was stamped; `0` means EMPTY/never-stamped. The FILLING-marker EXPIRY is NOT
    /// stored — it is derived at check time as `spawnedAtMs + autoHealConfig.provisioningTimeout()`
    /// (the single source of truth for the timeout is the shared auto-heal `TimeSpan`; per the
    /// project rule, derived deadline instants are not persisted). `occupantEpoch` is a monotonic,
    /// slot-local generation counter; `0` means empty/never-occupied. `supersededNodeId` records the
    /// predecessor occupant this assignment replaced; `none()` on first fill.
    ///
    /// Backward compatibility (legacy slot-based-membership convergence, §4.2; spec removed, see git history): the legacy
    /// construction sites that passed a `deadlineMs` argument still compile via the deadline-arg
    /// constructors and `provisioningSlotValue(..)` factories below, which discard the now-derived
    /// deadline. Mirrors the trailing-field backward-compat pattern used across `AetherValue`.
    record ProvisioningSlotValue(long spawnedAtMs,
                                 Option<NodeId> assignedNodeId,
                                 long occupantEpoch,
                                 Option<NodeId> supersededNodeId) implements AetherValue {
        public ProvisioningSlotValue {
            if (assignedNodeId == null) {
                assignedNodeId = Option.none();
            }

            if (supersededNodeId == null) {
                supersededNodeId = Option.none();
            }
        }

        /// Backward-compatible constructor — preserves call sites that passed the now-derived
        /// `deadlineMs` (discarded). Defaults `occupantEpoch = 0`, `supersededNodeId = none()`.
        public ProvisioningSlotValue(long spawnedAtMs, long deadlineMs, Option<NodeId> assignedNodeId) {
            this(spawnedAtMs, assignedNodeId, 0L, Option.none());
        }

        /// Backward-compatible 5-arg constructor — preserves the pre-remodel fenced-form call sites
        /// that passed `deadlineMs` at position 1 (discarded; expiry is derived now).
        public ProvisioningSlotValue(long spawnedAtMs,
                                     long deadlineMs,
                                     Option<NodeId> assignedNodeId,
                                     long occupantEpoch,
                                     Option<NodeId> supersededNodeId) {
            this(spawnedAtMs, assignedNodeId, occupantEpoch, supersededNodeId);
        }

        public static ProvisioningSlotValue provisioningSlotValue(long spawnedAtMs) {
            return new ProvisioningSlotValue(spawnedAtMs, Option.none(), 0L, Option.none());
        }

        /// Backward-compatible factory — `deadlineMs` discarded (derived).
        public static ProvisioningSlotValue provisioningSlotValue(long spawnedAtMs, long deadlineMs) {
            return new ProvisioningSlotValue(spawnedAtMs, Option.none(), 0L, Option.none());
        }

        public static ProvisioningSlotValue provisioningSlotValue(long spawnedAtMs, NodeId assignedNodeId) {
            return new ProvisioningSlotValue(spawnedAtMs, Option.option(assignedNodeId), 0L, Option.none());
        }

        /// Backward-compatible factory — `deadlineMs` discarded (derived).
        public static ProvisioningSlotValue provisioningSlotValue(long spawnedAtMs,
                                                                  long deadlineMs,
                                                                  NodeId assignedNodeId) {
            return new ProvisioningSlotValue(spawnedAtMs, Option.option(assignedNodeId), 0L, Option.none());
        }

        public ProvisioningSlotValue withAssignedNode(NodeId nodeId) {
            return new ProvisioningSlotValue(spawnedAtMs, Option.option(nodeId), occupantEpoch, supersededNodeId);
        }
    }

    record SpokesmanValue(List<String> communities,
                          Epoch assignedEpoch,
                          HlcTimestamp assignedAt,
                          long version,
                          SpokesmanStatus status,
                          String failureReason) implements AetherValue {
        public SpokesmanValue {
            communities = communities == null
                          ? List.of()
                          : List.copyOf(communities);
            if (assignedEpoch == null) {
                assignedEpoch = Epoch.ZERO;
            }

            if (assignedAt == null) {
                assignedAt = HlcTimestamp.ZERO;
            }

            if (status == null) {
                status = SpokesmanStatus.ASSIGNED;
            }

            if (failureReason == null) {
                failureReason = "";
            }
        }

        public static SpokesmanValue spokesmanValue(List<String> communities,
                                                    Epoch assignedEpoch,
                                                    HlcTimestamp assignedAt,
                                                    long version) {
            return new SpokesmanValue(communities, assignedEpoch, assignedAt, version, SpokesmanStatus.ASSIGNED, "");
        }

        public SpokesmanValue withStatus(SpokesmanStatus newStatus) {
            return new SpokesmanValue(communities, assignedEpoch, assignedAt, version, newStatus, failureReason);
        }

        public SpokesmanValue withFailure(String reason) {
            return new SpokesmanValue(communities, assignedEpoch, assignedAt, version, SpokesmanStatus.FAILED, reason);
        }
    }

    /// #1978 / #2160 (I-36): a holder's reference to a stream-registry entry (see `AetherKey.StreamRegistryHolderKey`). Its existence is
    /// the reference; it carries when it was taken and the version of this life of the key.
    ///
    /// **Removal-fenced (#806 [WitnessedRemoval]).** One holder key names every activation of an artifact on a node (attempt 0), so a
    /// bare `Remove(key)` cannot tell the reference it read from a later one: a late release of the previous activation, or a departure
    /// sweep that lands after the node came back and acquired again, would delete the live reference. Every remover therefore carries the
    /// value it read as its witness, and the applier deletes the key only while that exact value is committed. A re-acquire of a held key
    /// writes the next `holderVersion` ([VersionFenced]), so any value read before it no longer matches; a key acquired again after its
    /// removal restarts at [#FIRST_VERSION] with its own acquire time, which a witness read from the previous life does not equal.
    record StreamRegistryHolderValue(long acquiredAtEpochMillis, long holderVersion) implements AetherValue, WitnessedRemoval {
        /// The version of a reference taken on a key that holds none; the applier does not fence a first write.
        public static final long FIRST_VERSION = 1L;

        public static StreamRegistryHolderValue streamRegistryHolderValue(long acquiredAtEpochMillis,
                                                                          long holderVersion) {
            return new StreamRegistryHolderValue(acquiredAtEpochMillis, holderVersion);
        }

        /// The value a re-acquire of the key holding THIS value writes: the next version, stamped `acquiredAtEpochMillis`.
        public StreamRegistryHolderValue reacquired(long acquiredAtEpochMillis) {
            return new StreamRegistryHolderValue(acquiredAtEpochMillis, holderVersion + 1);
        }

        @Override
        public long fenceVersion() {
            return holderVersion;
        }
    }

    // Stage 1 (stream-namespaces) additive graft: stream-registry value. Added alongside the
    // retained ClusterEventValue (cluster-events replacement is a later stage).
    /// Consensus-replicated form of [StreamRegistryEntry].
    ///
    /// Single-key collapse of the spec's `stream-meta:{addr}` and `stream-refs:{addr}` (§7.1, §7.2)
    /// — implementation choice for atomic refcount mutation in the same consensus round as the
    /// SliceNodeValue update (§8.5). The conceptual separation in the spec is preserved at the
    /// reader/writer API but the wire form is one record.
    record StreamRegistryValue(StreamRegistryEntry entry) implements AetherValue {
        public static StreamRegistryValue streamRegistryValue(StreamRegistryEntry entry) {
            return new StreamRegistryValue(entry);
        }
    }

    // Stage 2 (stream-namespaces) additive graft: per-blueprint resolved alias->ResourceAddress map.
    /// Per-blueprint resolved alias→`ResourceAddress` map persisted at deploy time.
    ///
    /// Kept as `List<NamedAddress>` instead of `Map<String, ResourceAddress>` so the compile-time
    /// codec processor doesn't have to handle a `Map<K, V>` where `V` is a record-typed codec
    /// element (only `Map<String, String>` is exercised by the processor today; List-of-record
    /// is explicitly tested).
    ///
    /// Spec reference: event-stream-namespaces §8.5 (resolved address required for slice-time
    /// refcount accounting).
    record BlueprintStreamBindingsValue(List<NamedAddress> bindings) implements AetherValue {
        public BlueprintStreamBindingsValue {
            bindings = bindings == null
                       ? List.of()
                       : List.copyOf(bindings);
        }

        public static BlueprintStreamBindingsValue blueprintStreamBindingsValue(List<NamedAddress> bindings) {
            return new BlueprintStreamBindingsValue(bindings);
        }

        public Option<ResourceAddress> addressFor(String alias) {
            return Option.option(bindings.stream().filter(b -> b.alias()
                                                                .equals(alias)).findFirst().orElse(null)).map(NamedAddress::address);
        }

        public record NamedAddress(String alias, ResourceAddress address) {
            public static NamedAddress namedAddress(String alias, ResourceAddress address) {
                return new NamedAddress(alias, address);
            }
        }
    }

    /// Payload of an [AetherKey.EntityCheckpointKey] — where a partition's folded state lives and how far
    /// forward it accounts for (#345 I3).
    ///
    /// `blockIdHex` names a block in the node's stream storage, whose tier chain ends in a DHT tier, so
    /// any node can fetch it. `throughOffset` is the LAST log offset folded into that block: a recovering
    /// owner loads the block and then replays from `throughOffset + 1`.
    ///
    /// The offset is what makes this safe to act on. A recovering node compares `throughOffset + 1`
    /// against the earliest offset it can still read, and refuses when the two do not meet — see
    /// `EntityLogSubstrate#earliestRetainedOffset`. Storing the block id without the offset would leave a
    /// reader unable to tell a complete recovery from one silently missing every mutation in the gap.
    ///
    /// ## Why the name says "Fold" — historical, and now load-bearing for a different reason
    /// This type was named to dodge a tag collision. Codec tags were derived purely by hashing the
    /// fully-qualified type name into a 16256-slot space, and the obvious name, `EntityCheckpointValue`,
    /// hashed to 7612 — already claimed by `org.pragmatica.cluster.metrics.HealthHintWire`. Registering
    /// both threw at `NodeCodecs` static init and poisoned every test that touched it.
    ///
    /// That derivation is gone. System types now carry hand-assigned tags in
    /// `org.pragmatica.serialization.SystemTags`, so this type's tag no longer depends on its name and
    /// the collision cannot recur. The name still matters, but the reason inverted: the SystemTags key
    /// IS the fully-qualified name, so a rename leaves the entry unmatched, drops the type into the
    /// hashed user range, and fails the build at `SliceCodec#systemCodec`. Renaming is therefore a
    /// deliberate two-step — rename, then re-key — and a tag, once assigned, is never renumbered.
    ///
    /// @param throughOffset last log offset folded into the snapshot
    /// @param blockIdHex    content id of the snapshot block in stream storage
    /// @param timestamp     wall-clock ms the checkpoint was written, for operator diagnosis only —
    ///                      never for ordering, which is `throughOffset`'s job
    /// [org.pragmatica.cluster.state.kvstore.MonotonicFenced]: the checkpoint claim is a running
    /// max — the retention floor reclaims log segments below it, so the applier refuses a Put that
    /// would LOWER the committed `throughOffset` (#700; a lower honest claim landing after a higher
    /// one would leave the records between them on no reachable node). Equal offsets are accepted:
    /// a fresh snapshot at unchanged coverage replaces the block pointer harmlessly.
    record EntityFoldCheckpointValue(long throughOffset, String blockIdHex, long timestamp) implements AetherValue, org.pragmatica.cluster.state.kvstore.MonotonicFenced {
        @Override
        public long fenceWatermark() {
            return throughOffset;
        }

        public static EntityFoldCheckpointValue entityFoldCheckpointValue(long throughOffset, String blockIdHex) {
            return new EntityFoldCheckpointValue(throughOffset, blockIdHex, System.currentTimeMillis());
        }
    }

    /// Payload of an [AetherKey.EntitySeedOfferKey] — a parent partition's offer of its state to the children of a split
    /// (#3303, design r8.2 V1).
    ///
    /// `parentLife` is the offering parent's life and `L` is the parent's cut offset (`L = lastOffset`); the read-back pointer is
    /// `(L, blockIdHex)`. `parentOwnerEpoch` fences the owner that wrote it. `blockIdHex` names the seed block in stream storage.
    /// Each [OfferEntry] carries the `keyCount` and `timerCount` of one child for the preview and the events only; no arm reads
    /// them. A plain Put (V1): the owner writes it, so it carries no leader-authorization marker.
    ///
    /// @param parentLife       life of the offering parent
    /// @param L                the parent's cut offset (`lastOffset`); with `blockIdHex` the read-back pointer
    /// @param parentOwnerEpoch owner epoch of the parent that wrote the offer
    /// @param blockIdHex       content id of the seed block in stream storage
    /// @param entries          one entry per child the offer covers
    record EntitySeedOfferValue(long parentLife,
                                long L,
                                long parentOwnerEpoch,
                                String blockIdHex,
                                List<OfferEntry> entries) implements AetherValue {
        public EntitySeedOfferValue {
            entries = List.copyOf(entries);
        }

        public static EntitySeedOfferValue entitySeedOfferValue(long parentLife,
                                                                long L,
                                                                long parentOwnerEpoch,
                                                                String blockIdHex,
                                                                List<OfferEntry> entries) {
            return new EntitySeedOfferValue(parentLife, L, parentOwnerEpoch, blockIdHex, entries);
        }

        /// What one child takes from the offer: its id and how many keys and timers it adopts.
        public record OfferEntry(int child, long keyCount, long timerCount) {
            public static OfferEntry offerEntry(int child, long keyCount, long timerCount) {
                return new OfferEntry(child, keyCount, timerCount);
            }
        }
    }

    /// Payload of an [AetherKey.EntityArcWaiverKey] — the operator's recorded decision to accept the loss of a child's inherited
    /// base (#3303, design r8.2 V6, `accept-loss`).
    ///
    /// `case` is the admitted cause the waiver answers and `discarded` the block ids of the seed blocks given up. [LeaderAuthorized]:
    /// only the leader's `accept-loss` transaction may write it, so a plain Put is dropped.
    ///
    /// @param childLife  life of the child whose base is waived
    /// @param waiverCase admitted cause of the waiver
    /// @param discarded  block ids of the discarded seed blocks
    record EntityArcWaiverValue(long childLife, WaiverCase waiverCase, List<String> discarded) implements AetherValue, LeaderAuthorized {
        public EntityArcWaiverValue {
            discarded = List.copyOf(discarded);
        }

        public static EntityArcWaiverValue entityArcWaiverValue(long childLife,
                                                                WaiverCase waiverCase,
                                                                List<String> discarded) {
            return new EntityArcWaiverValue(childLife, waiverCase, discarded);
        }

        /// The causes `accept-loss` admits.
        @Codec
        public enum WaiverCase {
            BLOCK_LOST,
            UNDECODABLE,
            SEED_CORRUPT,
            CANNOT_REPRODUCE,
            FETCH_FAILED,
            ARC_PARENT_RELEASED,
            ARC_BASE_WITHHELD,
            /// Sentinel: a constant a newer node wrote that this one does not know.
            UNKNOWN
        }
    }

    /// The phase of a live DHT replication change (#1777, CTO ruling R1b).
    @Codec
    enum DhtReplicationStage {
        /// Committed; members are applying the new factors. Readers and writers use the transitional quorums.
        APPLYING,
        /// Every expected member reported the change applied, so every write from now on is acked at W_t or higher.
        /// Every core re-runs its catch-up for it.
        WRITERS_SWITCHED,
        /// Every core caught up after the writers switched: the new quorums apply cluster-wide.
        SETTLED,
        /// Wire sentinel: an ordinal this node cannot name decodes here. Never SETTLED, so a node that cannot read the
        /// stage keeps the transitional quorums. Must stay LAST.
        UNKNOWN
    }

    /// The cluster's latest DHT replication change, under [AetherKey.DhtReplicationChangeKey] (#1777, CTO ruling R1b).
    /// The switch to the new quorums is cluster-wide and committed: every node keeps W_t = max(W_old, W_new) and
    /// R_t = max(R_old, R_new) until this record reaches [DhtReplicationStage#SETTLED].
    ///
    /// - `version` — the committed cluster configuration version that carried the factors, which every report is
    ///   compared against: a report for an earlier version never advances this change.
    /// - `replicationFactor`, `confirmationFactor` — the factors this change installed.
    /// - `floorWriteQuorum`, `floorReadQuorum` — the strictest quorums of the factors it replaced, and of every earlier
    ///   change still unsettled when it was committed.
    /// - `sourceReplicationFactor` — the largest replication factor across those changes: the replica set at that factor
    ///   contains every replica set involved, and is what a core catches up from.
    /// - `since` — when the leader committed it (wall-clock ms), so the age survives a leader change.
    /// - `overdue` — the leader committed that the change has been unsettled for longer than the operator-attention
    ///   bound; it is the dedupe of the entering/leaving events.
    ///
    /// Leader-authorized: only a compare-and-set leader transaction writes it, so a stale leader, or a transition
    /// computed from a superseded record, is refused.
    record DhtReplicationChangeValue(long version,
                                     int replicationFactor,
                                     int confirmationFactor,
                                     int floorWriteQuorum,
                                     int floorReadQuorum,
                                     int sourceReplicationFactor,
                                     DhtReplicationStage stage,
                                     long since,
                                     boolean overdue) implements AetherValue, LeaderAuthorized {
        public DhtReplicationChangeValue {
            if (stage == null) {
                stage = DhtReplicationStage.UNKNOWN;
            }
        }

        public DhtReplicationChangeValue withStage(DhtReplicationStage next) {
            return new DhtReplicationChangeValue(version,
                                                 replicationFactor,
                                                 confirmationFactor,
                                                 floorWriteQuorum,
                                                 floorReadQuorum,
                                                 sourceReplicationFactor,
                                                 next,
                                                 since,
                                                 overdue);
        }

        public DhtReplicationChangeValue withOverdue(boolean next) {
            return new DhtReplicationChangeValue(version,
                                                 replicationFactor,
                                                 confirmationFactor,
                                                 floorWriteQuorum,
                                                 floorReadQuorum,
                                                 sourceReplicationFactor,
                                                 stage,
                                                 since,
                                                 next);
        }

        public boolean settled() {
            return stage == DhtReplicationStage.SETTLED;
        }
    }

    /// What one member reports about the latest DHT replication change, under [AetherKey.DhtReplicationReportKey]
    /// (#1777, CTO ruling R1b): `appliedVersion` is the configuration version whose factors it uses, and
    /// `caughtUpVersion` the change whose writers-switched catch-up it completed ([DhtReplicationStage#WRITERS_SWITCHED]).
    /// Either is `-1` before the first. `replica` says the member holds DHT partitions (a core): its catch-up is part of
    /// the settle. A worker holds none and reports what it applied only.
    record DhtReplicationReportValue(long appliedVersion, long caughtUpVersion, boolean replica) implements AetherValue {}

    /// The version of a leader-issued goal (deployment state machine spec R-1.6.1), ordered lexicographically and not
    /// packed: `viewSequence` is the committed `LeaderValue.viewSequence` of the issuing leader, which only grows across
    /// leader changes, and `counter` is that leader incarnation's own counter.
    @Codec
    record Generation(long viewSequence, long counter) implements Comparable<Generation> {
        @Override
        public int compareTo(Generation other) {
            var bySequence = Long.compare(viewSequence, other.viewSequence);

            return bySequence != 0
                   ? bySequence
                   : Long.compare(counter, other.counter);
        }
    }

    /// The boot identity of one process (spec R-1.6.2, C6): `bootIncarnation` is the SWIM boot incarnation and
    /// `bootToken` the random per-process boot token, where `0` means unknown. Staleness is decided by token
    /// equality, never by order.
    @Codec
    record ProcessIncarnation(long bootIncarnation, long bootToken) {}

    /// One incarnation of a NodeId (#4226 I-ID): the admission `epoch` of its record and the admitted `process`. Two pairs are the same
    /// incarnation only by `Incarnations.sameIncarnation` (aether-deployment fsm2): equal epochs and no positive evidence of a different process
    /// (C-4226-R5a), never by `equals`. An absent record is epoch 0 with the unknown process.
    @Codec
    record IncarnationPair(long epoch, ProcessIncarnation process) {
        public static IncarnationPair incarnationPair(long epoch, ProcessIncarnation process) {
            return new IncarnationPair(epoch, process);
        }
    }

    /// What the leader wants of one (node, artifact) pair (spec R-1.6.1).
    @Codec
    enum SliceGoal {
        LOADED,
        ACTIVE,
        UNLOADED,
        /// Wire sentinel required of every `@Codec` enum; not a goal the leader issues.
        UNKNOWN
    }

    /// What one node observed of one (node, artifact) pair (spec 1.6.2). Separate from the live `SliceState`, which keeps
    /// the old verbs and ROUTING until the old state machines are retired: UNLOADED is the tombstone a node leaves
    /// when it unloads (R-1.6.3). `UNKNOWN` is last and is the codec sentinel.
    @Codec
    enum SliceObservedState {
        LOADING,
        LOADED,
        ACTIVATING,
        ACTIVE,
        DEACTIVATING,
        FAILED,
        UNLOADING,
        UNLOADED,
        UNKNOWN
    }

    /// The leader's goal for one (node, artifact) pair, under [AetherKey.SliceDesiredKey] (spec R-1.6.1).
    /// [LeaderAuthorized]: the applier drops a bare Put and a witnessless Remove, so the leader writes it only
    /// inside a `LeaderTransaction`.
    record SliceDesiredValue(SliceGoal goal, Generation generation, long issuedAt) implements AetherValue, LeaderAuthorized {}

    /// What one node observed for one (node, artifact) pair, under [AetherKey.SliceObservedKey] (spec R-1.6.2).
    /// `version` is the [VersionFenced] chain: the first write is 1, each later write is the committed version + 1.
    /// `forGeneration` is the generation of the goal the chain executed and `incarnation` the writing process.
    /// [WitnessedRemoval]: a Remove is applied only with a witness equal to the committed value.
    record SliceObservedValue(SliceObservedState state,
                              long version,
                              Generation forGeneration,
                              ProcessIncarnation incarnation,
                              Option<String> failureReason,
                              boolean fatal,
                              int instanceNumber,
                              List<String> methods,
                              long transitionedAt) implements AetherValue, VersionFenced, WitnessedRemoval {
        public SliceObservedValue {
            methods = List.copyOf(methods);
        }

        @Override
        public long fenceVersion() {
            return version;
        }
    }

    /// The open apply of one blueprint, under [AetherKey.DeploymentApplyKey] (spec R-4.1.1): `attemptId` names the
    /// attempt and `previous` is what a rollback restores, where `none` means delete. No marker: the blueprint
    /// publish batch writes it, never the deployment state machine.
    record DeploymentApplyValue(String attemptId, Option<AppBlueprintValue> previous, long openedAt) implements AetherValue {}

    /// A node that did not answer a goal for the artifact (spec R-4.2.5): the goal's `generation` and `goal`, and
    /// the time `at` the retraction was decided.
    @Codec
    record UnresponsiveEntry(Generation generation, SliceGoal goal, long at) {}

    /// The durable failure judgment of one artifact, under [AetherKey.ArtifactJudgmentKey] (spec R-4.2.1):
    /// `permanentFailure` and `retries` replace `permanentlyFailed` and `retryCounters`, and `unresponsive` holds the
    /// nodes excluded from placement. [LeaderAuthorized]: every write is a `LeaderTransaction` mutation.
    ///
    /// `retries` is the transient-failure count **per node** (R-3.3.7: "the counter for (artifact, node)"). It replaces
    /// phase 1's single `int`: one count per artifact would let transient failures on different nodes add up to a
    /// cluster-wide condemnation of a slice healthy elsewhere, which is the wrongful condemnation #922 removed.
    ///
    /// `judgedAttempts` (#2759, CF-8) names the attempts the permanent mark judged: the [AppBlueprintValue#attemptId]
    /// of every blueprint declaring the artifact when the mark was decided. Under ALL_OR_NOTHING the mark rolls back
    /// only an open apply of one of these attempts, so a republish (a fresh attempt) is never rolled back by an older
    /// mark, whichever of its publish batch and the judgment removal commits first. Empty when there is no mark. Held sorted, so
    /// equal values encode to equal bytes.
    record ArtifactJudgmentValue(boolean permanentFailure,
                                 Map<NodeId, Integer> retries,
                                 Map<NodeId, UnresponsiveEntry> unresponsive,
                                 Set<String> judgedAttempts) implements AetherValue, LeaderAuthorized {
        public ArtifactJudgmentValue {
            retries = Map.copyOf(retries);
            unresponsive = Map.copyOf(unresponsive);
            judgedAttempts = Collections.unmodifiableSortedSet(new TreeSet<>(judgedAttempts));
        }
    }

    /// The declared state of one route of one artifact, under [AetherKey.DeclaredRouteKey] (#3389): which blueprint and which
    /// attempt declared it, and its [RouteState]. [LeaderAuthorized]: every write is a `LeaderTransaction` mutation expecting the
    /// committed row, so a late `Published` can never overwrite `Failed`.
    record DeclaredRouteValue(String blueprintId, String attemptId, RouteState state) implements AetherValue, LeaderAuthorized {
        public static DeclaredRouteValue declaredRouteValue(String blueprintId, String attemptId, RouteState state) {
            return new DeclaredRouteValue(blueprintId, attemptId, state);
        }
    }

    /// One route a blueprint declares for one of its artifacts (#3389): the HTTP method and the path template, as the slice's
    /// topology states them. The element of [AppBlueprintValue#declaredRoutes].
    record DeclaredRoute(String httpMethod, String pathTemplate) {
        public static DeclaredRoute declaredRoute(String httpMethod, String pathTemplate) {
            return new DeclaredRoute(httpMethod, pathTemplate);
        }
    }

    /// Whether a node id is recorded as departed or as admitted (spec R-4.3.0).
    @Codec
    enum DepartureState {
        DEPARTED,
        ADMITTED,
        /// Wire sentinel required of every `@Codec` enum; not a state the leader records.
        UNKNOWN
    }

    /// Why a node was recorded as departed (spec R-4.3.0). `STALE` is the inferred departure, written when the
    /// node class's own absence bound passed without a departure input.
    @Codec
    enum DepartureCause {
        NODE_REMOVED,
        WORKER_LEAVE,
        SELF_SHUTDOWN,
        STALE,
        /// Wire sentinel required of every `@Codec` enum; not a cause the leader records.
        UNKNOWN
    }

    /// The fenced departure record of one node id, under [AetherKey.NodeDepartureKey] (spec R-4.3.0, 4.3): `epoch` and
    /// `process` name the admission that departed or was admitted, and are `0` / unknown when the leader never saw the
    /// admission. `cause` is present for DEPARTED only. [LeaderAuthorized]: every write is a `LeaderTransaction`
    /// mutation expecting the value the leader observed.
    record NodeDepartureValue(DepartureState state,
                              long epoch,
                              ProcessIncarnation process,
                              Option<DepartureCause> cause,
                              long decidedAt) implements AetherValue, LeaderAuthorized {}

    /// The directive receipt of one node id, under [AetherKey.DirectiveReceiptKey] (#3828): the committed fact that the cluster FSM issued an
    /// activation directive to that node id. `role` is the role of the directive it was issued with. [LeaderAuthorized]: every write is a
    /// `LeaderTransaction` mutation. Inert at this lane: nothing writes or reads it.
    record DirectiveReceiptValue(String role) implements AetherValue, LeaderAuthorized {
        public static DirectiveReceiptValue directiveReceiptValue(String role) {
            return new DirectiveReceiptValue(role);
        }
    }

    /// The admission epoch high-water of the cluster, under [AetherKey.AdmissionEpochKey] (#4226 I-EPOCH): the largest admission epoch committed
    /// since the store last started from zero. Every admission commits `max(highWater, epochOf(expected)) + 1` and writes it here in the same
    /// leader transaction, expecting the value it read, so no epoch is reused across retires or NodeIds. [LeaderAuthorized]: every write is a
    /// `LeaderTransaction` mutation.
    record AdmissionEpochValue(long highWater) implements AetherValue, LeaderAuthorized {
        public static AdmissionEpochValue admissionEpochValue(long highWater) {
            return new AdmissionEpochValue(highWater);
        }
    }

    /// #2981: whether a remote backup is configured for the cluster, as the leader committed it.
    @Codec
    enum BackupRemoteState {
        NO_REMOTE,
        REMOTE,
        /// Wire sentinel required of every `@Codec` enum; not a state the leader records.
        UNKNOWN
    }

    /// The committed fact "a remote backup is configured", under [AetherKey.BackupRemoteKey] (#2981). [LeaderAuthorized]: every write is a
    /// `LeaderTransaction` mutation. [TransitionFenced]: once REMOTE is committed, NO_REMOTE is refused and so is the removal of the key.
    /// A leader whose own configuration has no remote therefore cannot turn it off.
    record BackupRemoteValue(BackupRemoteState state) implements AetherValue, LeaderAuthorized, TransitionFenced {
        private static final Cause UNKNOWN_STATE = Causes.cause("The state of the remote backup setting is unknown");

        public static BackupRemoteValue backupRemoteValue(BackupRemoteState state) {
            return new BackupRemoteValue(state);
        }

        /// NO_REMOTE follows only itself or an absent key: over any other committed value, an undecodable state included, it could hide a remote.
        @Override
        public boolean admitsFrom(Option<Object> committed) {
            return switch (state) {
                case REMOTE -> true;
                case NO_REMOTE -> committed.map(this::equals).or(true);
                case UNKNOWN -> false;
            };
        }

        /// Never: a removal followed by a first write of NO_REMOTE would be the refused step in two.
        @Override
        public boolean admitsRemoval() {
            return false;
        }

        /// Only the codec sentinel is no legal state.
        @Override
        public Option<Cause> restoreRefusal() {
            return state == BackupRemoteState.UNKNOWN
                   ? Option.some(UNKNOWN_STATE)
                   : Option.none();
        }
    }

    /// Where an admitted process stands (O3-1, q4 7.1): the identity facet of [NodeLifecycleValue]. `TERMINATED` is final (I-J8).
    @Codec
    enum IdentityState {
        ADMITTED,
        DEPARTED,
        TERMINATED,
        /// Wire sentinel required of every `@Codec` enum; not a state the leader records.
        UNKNOWN
    }

    /// Why a node id ended: the six ranks of the terminator (membership overhaul spec 2.1). `UNKNOWN` is last and is the codec sentinel.
    @Codec
    enum IdentityCause {
        OPERATOR,
        OPERATOR_FORCE,
        REPLACED,
        RETIRED,
        DRAINED,
        GONE,
        /// Wire sentinel required of every `@Codec` enum; not a cause the leader records.
        UNKNOWN;
        /// One of the six ranks the terminator writes.
        public boolean isWriterRank() {
            return this != UNKNOWN;
        }
    }

    /// The phase of a node's capacity reservation. The first three and `UNKNOWN` are `CapacityReservationPhase`, unchanged; `FREED` is the
    /// tombstone that replaces the delete of today's release (I-O1). `UNKNOWN` is last and is the codec sentinel.
    @Codec
    enum CapacityPhase {
        DISPATCHED,
        OBSERVED,
        RELEASED,
        FREED,
        UNKNOWN
    }

    /// Why a capacity was freed (q4 7.1.2). `UNKNOWN` is last and is the codec sentinel.
    @Codec
    enum FreedCause {
        REFUSED,
        ABSENT_CONFIRMED,
        OPERATOR_CLEAR,
        TERMINATED,
        EXTERNAL_RELEASED,
        /// Wire sentinel required of every `@Codec` enum; not a cause the leader records.
        UNKNOWN;
        /// A cause the leader records.
        public boolean isCause() {
            return this != UNKNOWN;
        }
    }

    /// The identity facet of a node's lifecycle record: the process admitted for the node id, its epoch (+1 per admission, leader-assigned),
    /// and, once ended, the cause. `supersededBy` stays on `CapacityAdmissionValue` in rc5.
    @Codec
    record IdentityFacet(IdentityState state,
                         long epoch,
                         ProcessIncarnation process,
                         String role,
                         Option<IdentityCause> cause,
                         long decidedAt) {
        public IdentityFacet admitted(ProcessIncarnation bound, long now) {
            return new IdentityFacet(IdentityState.ADMITTED, epoch + 1, bound, role, none(), now);
        }

        public IdentityFacet departed(long now) {
            return new IdentityFacet(IdentityState.DEPARTED, epoch, process, role, cause, now);
        }

        public IdentityFacet terminated(IdentityCause why, long now) {
            return new IdentityFacet(IdentityState.TERMINATED, epoch, process, role, some(why), now);
        }
    }

    /// The capacity facet of a node's lifecycle record: `CapacityReservationValue` plus the tombstone fields. `freedCause` and `freedAt` are
    /// present for `FREED` only.
    @Codec
    record CapacityFacet(String sourceName,
                         String sourceBinding,
                         String intendedRole,
                         CapacityPhase phase,
                         Option<FreedCause> freedCause,
                         Option<Long> freedAt) {
        public CapacityFacet withPhase(CapacityPhase next) {
            return new CapacityFacet(sourceName, sourceBinding, intendedRole, next, freedCause, freedAt);
        }

        public CapacityFacet freed(FreedCause why, long now) {
            return new CapacityFacet(sourceName, sourceBinding, intendedRole, CapacityPhase.FREED, some(why), some(now));
        }
    }

    /// The lifecycle record of one node id, under [AetherKey.NodeIdentityKey] (O3, q4 7.1; owner ruling c37a7c11e2): the identity facet
    /// (membership overhaul spec 2.1) and the capacity facet (the reservation) of the same node id, so a node's life is one record. A record is
    /// never deleted (I-O1). [LeaderAuthorized]: every write is a `LeaderTransaction` mutation expecting the WHOLE value the leader read, so a
    /// change to one facet cannot overwrite a concurrent change to the other (I-O4).
    record NodeLifecycleValue(Option<IdentityFacet> identity, Option<CapacityFacet> capacity) implements AetherValue, LeaderAuthorized {}

    /// The active garbage-collection sweep of the global ring (DHT Wave 1 D2): the stamp the running sweep started under.
    record GlobalGcSweepValue(GcStamp activeSweepStart) implements AetherValue {
        public static GlobalGcSweepValue globalGcSweepValue(GcStamp activeSweepStart) {
            return new GlobalGcSweepValue(activeSweepStart);
        }
    }

    /// The delete log of one partition of the global ring (DHT Wave 1 D2, D-I2b): `entries` is ONE gap-free sequence,
    /// ordered lexicographically by `(authInc, delIdx)`.
    ///
    /// D-I2b, enforced by the compact constructor so that no writer and no decoding replica can hold a log that breaks it
    /// (the generated decoder builds the record through its canonical constructor). Each entry is well formed on its own:
    /// a [DeleteLogEntry.DeleteEvent] has `delIdx >= 1`; an [DeleteLogEntry.IncarnationClose] has `lastRetainedIdx >= 0` and
    /// `nextInc == prevInc + 1` (C-D2-INC-1 R2: an incarnation advances by exactly one, a jump would leave an incarnation
    /// with no close). Between neighbours: within an incarnation each `delIdx` is the previous plus 1 and `authInc` does not
    /// change (an incarnation changes only through a close); a close names the incarnation and index it ends, so after a
    /// delete it carries that delete's `authInc` and `delIdx`, and after another close it carries that close's `nextInc` and
    /// index 0 (C-D2-INC-1 R1: a second restore with no committed deletes in between is the same transition again); the
    /// next delete after a close is `(nextInc, 1)`. The FIRST entry is not constrained to index 1, because a compacted log
    /// starts mid-sequence. The constructor throws on a violation, as [DrainLedger]'s does (a construction invariant of a
    /// value type).
    record GlobalDeleteLogValue(int partition, List<DeleteLogEntry> entries) implements AetherValue {
        public GlobalDeleteLogValue {
            entries = List.copyOf(entries);
            requireGapFree(entries);
        }

        public static GlobalDeleteLogValue globalDeleteLogValue(int partition, List<DeleteLogEntry> entries) {
            return new GlobalDeleteLogValue(partition, entries);
        }

        @SuppressWarnings("JBCT-EX-01")
        private static void requireGapFree(List<DeleteLogEntry> entries) {
            var broken = IntStream.range(0, entries.size()).filter(index -> !continuesAt(entries, index)).findFirst();

            if (broken.isPresent()) {
                throw new IllegalArgumentException("a delete log is one gap-free sequence (D-I2b); entry " + broken.getAsInt()
                                                  + " breaks it");
            }
        }

        private static boolean continuesAt(List<DeleteLogEntry> entries, int index) {
            return isWellFormed(entries.get(index)) && (index == 0 || follows(entries.get(index - 1), entries.get(index)));
        }

        private static boolean isWellFormed(DeleteLogEntry entry) {
            return switch (entry) {
                case DeleteLogEntry.DeleteEvent event -> event.delIdx() >= 1;
                case DeleteLogEntry.IncarnationClose close -> close.lastRetainedIdx() >= 0 && advancesByOne(close);
            };
        }

        // `nextInc > prevInc` guards the wrap of `prevInc + 1` at Long.MAX_VALUE.
        private static boolean advancesByOne(DeleteLogEntry.IncarnationClose close) {
            return close.nextInc() > close.prevInc() && close.nextInc() == close.prevInc() + 1;
        }

        private static boolean follows(DeleteLogEntry previous, DeleteLogEntry next) {
            return switch (previous) {
                case DeleteLogEntry.DeleteEvent before -> followsEvent(before, next);
                case DeleteLogEntry.IncarnationClose before -> followsClose(before, next);
            };
        }

        private static boolean followsEvent(DeleteLogEntry.DeleteEvent before, DeleteLogEntry next) {
            return switch (next) {
                case DeleteLogEntry.DeleteEvent event -> event.authInc() == before.authInc() && event.delIdx() == before.delIdx() + 1;
                case DeleteLogEntry.IncarnationClose close -> closes(close, before.authInc(), before.delIdx());
            };
        }

        private static boolean followsClose(DeleteLogEntry.IncarnationClose before, DeleteLogEntry next) {
            return switch (next) {
                case DeleteLogEntry.DeleteEvent event -> event.authInc() == before.nextInc() && event.delIdx() == 1;
                case DeleteLogEntry.IncarnationClose close -> closes(close, before.nextInc(), 0);
            };
        }

        /// The one transition predicate of both close arms: the close ends incarnation `inc`, whose last retained delete is
        /// `retainedIdx` (0 when none was committed).
        private static boolean closes(DeleteLogEntry.IncarnationClose close, long inc, long retainedIdx) {
            return close.prevInc() == inc && close.lastRetainedIdx() == retainedIdx;
        }
    }

    /// The encryption marker of one storage namespace (DHT Wave 1 D2, U5): a tiny write-once boolean (well under 500 B) kept
    /// in Core KV, so it is backed up and survives a cold restart.
    record EncryptionMarkerValue(boolean encrypted) implements AetherValue {
        public static EncryptionMarkerValue encryptionMarkerValue(boolean encrypted) {
            return new EncryptionMarkerValue(encrypted);
        }
    }

    /// The unit value of [AetherKey.EncryptionMarkerCoveredKey] (O-1219-ENC-B): its presence records that a remote backup push
    /// holding the namespace's encryption marker (`true`) completed; it does NOT mean that backup is restorable. A dedicated
    /// value, never [EncryptionMarkerValue], so the key-to-value binding cannot be mis-bound (C-ENC-B-CENSUS Q1).
    record EncryptionMarkerCoveredValue() implements AetherValue {
        public static EncryptionMarkerCoveredValue encryptionMarkerCoveredValue() {
            return new EncryptionMarkerCoveredValue();
        }
    }

    /// The pointer to an artifact's block manifest (DHT Wave 1 D2, U2): `manifestBlockId` is the raw 32-byte SHA-256 of the
    /// manifest block and `archivedAt` the epoch millis of the archive, absent while the version is live. The archived
    /// state lives here, in the pointer, because the pointer is committed after the manifest.
    ///
    /// **Value equality (R-2).** The record holds a `byte[]`, so it overrides `equals`, `hashCode` and `toString` over the
    /// array's contents and copies the array on construction and on access, as [ArtifactContentValue] does.
    ///
    /// **Grow-only (ruling C-D7U2-1.am2 Q-A).** A later write merges into the committed pointer ([GrowOnlyMergeable]): the committed
    /// manifest id stays and an archive time, once committed, stays, so a late live pointer can never un-archive a file. No operation
    /// clears `archivedAt`.
    record ArtifactPointerValue(byte[] manifestBlockId, Option<Long> archivedAt) implements AetherValue, GrowOnlyMergeable<ArtifactPointerValue> {
        public ArtifactPointerValue {
            manifestBlockId = manifestBlockId.clone();
        }

        public static ArtifactPointerValue artifactPointerValue(byte[] manifestBlockId, Option<Long> archivedAt) {
            return new ArtifactPointerValue(manifestBlockId, archivedAt);
        }

        @Override
        public byte[] manifestBlockId() {
            return manifestBlockId.clone();
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof ArtifactPointerValue that
                   && Arrays.equals(manifestBlockId, that.manifestBlockId)
                   && archivedAt.equals(that.archivedAt);
        }

        @Override
        public int hashCode() {
            return 31 * archivedAt.hashCode() + Arrays.hashCode(manifestBlockId);
        }

        @Override
        public String toString() {
            return "ArtifactPointerValue[manifestBlockId=" + HexFormat.of().formatHex(manifestBlockId)
                 + ", archivedAt=" + archivedAt
                 + "]";
        }

        /// The committed manifest id wins; the committed archive time wins, and this one fills it only while it is absent.
        @Override
        public ArtifactPointerValue mergeInto(ArtifactPointerValue committed) {
            return artifactPointerValue(committed.manifestBlockId, committed.archivedAt.orElse(archivedAt));
        }
    }

    /// The stream control-plane values of the streams redesign (spec 3.2; ruling C-STR-1 Q5): one namespace so the stream value types cannot be
    /// confused with the legacy ones of the same name above (`ConsumerGroupValue`) or with slice-api's `RetentionPolicy`, and so the `FenceTarget`
    /// below cannot be confused with aether-stream's. A plain interface, not a permitted subtype: the values below implement [AetherValue]
    /// themselves, and the helper records and enums are nested in it, each annotated `@Codec` because the codec processor does not walk a plain nested interface.
    interface Streams {
        /// Resolves a human address to the active stream uid (spec 3.2, `StreamNameIndexKey`). [LeaderAuthorized]: a bare `Put` is dropped, so
        /// only a leader transaction writes it.
        record StreamNameIndexValue(StreamUid uid) implements AetherValue, LeaderAuthorized {
            public static StreamNameIndexValue streamNameIndexValue(StreamUid uid) {
                return new StreamNameIndexValue(uid);
            }
        }

        /// The lifecycle of a stream; a tombstoned stream never becomes active again (#1883).
        @Codec
        enum StreamLifecycleState {
            ACTIVE,
            TOMBSTONED,
            UNKNOWN
        }

        /// How the declared retention kinds combine: the floor is the highest of them (`ANY`) or the lowest (`ALL`).
        @Codec
        enum RetentionCombinator {
            ANY,
            ALL,
            UNKNOWN
        }

        /// The retention a stream declares (spec 3.2; kinds `time | until_consumed | count | size`). A kind that is not declared is `none` (or
        /// `false` for `untilConsumed`); the combinator says how the declared kinds combine.
        @Codec
        record RetentionPolicy(Option<Long> maxAgeMs,
                               Option<Long> maxBytes,
                               Option<Long> maxCount,
                               boolean untilConsumed,
                               RetentionCombinator combinator) {
            public static RetentionPolicy retentionPolicy(Option<Long> maxAgeMs,
                                                          Option<Long> maxBytes,
                                                          Option<Long> maxCount,
                                                          boolean untilConsumed,
                                                          RetentionCombinator combinator) {
                return new RetentionPolicy(maxAgeMs, maxBytes, maxCount, untilConsumed, combinator);
            }
        }

        /// Settings of a stream copied from its [StreamConfig]. `maxEventSizeBytes`, `encryptionKeyId` and the truncation of `declaration` are
        /// fixed for the stream's life; the remaining settings may change. `encryptionKeyId` NAMES the key records are encrypted with; the key itself
        /// is never stored here.
        @Codec
        record StreamSettings(long maxEventSizeBytes,
                              ConsistencyMode consistencyMode,
                              StreamCompression compression,
                              Option<String> encryptionKeyId,
                              Option<StreamDeclaration> declaration) {
            public static StreamSettings streamSettings(long maxEventSizeBytes,
                                                        ConsistencyMode consistencyMode,
                                                        StreamCompression compression,
                                                        Option<String> encryptionKeyId,
                                                        Option<StreamDeclaration> declaration) {
                return new StreamSettings(maxEventSizeBytes, consistencyMode, compression, encryptionKeyId, declaration);
            }

            /// The first fixed setting `incoming` changes against these, none when it may replace them: [StreamConfigChange#immutableKeyChange].
            public Option<StreamConfigChange> refusedChange(StreamSettings incoming) {
                return StreamConfigChange.immutableKeyChange(maxEventSizeBytes,
                                                             incoming.maxEventSizeBytes,
                                                             encryptionKeyId,
                                                             incoming.encryptionKeyId,
                                                             declaration,
                                                             incoming.declaration);
            }
        }

        /// The authoritative configuration and lifecycle of one stream (`StreamDefKey`). `incarnation` is that of the [StreamConfig] the definition
        /// is derived from: a stream deleted and created again under the same address has another one, and another definition. `cf` is the REQUESTED
        /// confirmation factor; each partition's effective one is `PartitionMetaValue.cf` (A-STR-1 Q8). [LeaderAuthorized] and [TransitionFenced]:
        /// durability only increases (#1883) and the settings fixed for a stream's life stay (see [StreamSettings]), decided by [#admitsFrom], the
        /// one enforcer.
        record StreamDefValue(StreamAddress address,
                              int partitions,
                              int rf,
                              int cf,
                              String storageInstance,
                              RetentionPolicy retention,
                              StreamLifecycleState state,
                              long createdAtMs,
                              long incarnation,
                              StreamSettings settings) implements AetherValue, LeaderAuthorized, TransitionFenced {
            public static StreamDefValue streamDefValue(StreamAddress address,
                                                        int partitions,
                                                        int rf,
                                                        int cf,
                                                        String storageInstance,
                                                        RetentionPolicy retention,
                                                        StreamLifecycleState state,
                                                        long createdAtMs,
                                                        long incarnation,
                                                        StreamSettings settings) {
                return new StreamDefValue(address,
                                          partitions,
                                          rf,
                                          cf,
                                          storageInstance,
                                          retention,
                                          state,
                                          createdAtMs,
                                          incarnation,
                                          settings);
            }

            /// A first write is a step from nothing: an active stream with a positive shape. Any later write may raise `rf` and `cf`, change the
            /// retention and the settings that are not fixed for the stream's life (see [StreamSettings]) and tombstone the stream, and changes
            /// nothing else: `partitions`, `storageInstance`, `address`, `createdAtMs` and `incarnation` are the stream's identity, and a
            /// tombstoned stream stays tombstoned. A committed value of another type cannot sit under the key; it is read as no value.
            @Override
            public boolean admitsFrom(Option<Object> committed) {
                return committed.filter(StreamDefValue.class::isInstance)
                                .map(StreamDefValue.class::cast)
                                .fold(this::isFirstWrite, this::isStepFrom);
            }

            /// Why a restore may not install this value, none when it may; see [StreamDefRestoreRefusal]. A tombstoned definition is installed as it
            /// was backed up, although no stream begins tombstoned: it keeps the old stream identity from coming back.
            @Override
            public Option<Cause> restoreRefusal() {
                return StreamDefRestoreRefusal.restoreRefusal(this);
            }

            /// Removal is legal only once the stream is tombstoned: a live stream is retired through its lifecycle, never deleted from under it.
            @Override
            public boolean admitsRemoval() {
                return state == StreamLifecycleState.TOMBSTONED;
            }

            private boolean isFirstWrite() {
                return state == StreamLifecycleState.ACTIVE
                       && partitions >= 1
                       && rf >= 1
                       && cf >= 1;
            }

            private boolean isStepFrom(StreamDefValue from) {
                return state != StreamLifecycleState.UNKNOWN
                       && (from.state != StreamLifecycleState.TOMBSTONED || state == StreamLifecycleState.TOMBSTONED)
                       && rf >= from.rf
                       && cf >= from.cf
                       && partitions == from.partitions
                       && storageInstance.equals(from.storageInstance)
                       && address.equals(from.address)
                       && createdAtMs == from.createdAtMs
                       && incarnation == from.incarnation
                       && from.settings.refusedChange(settings)
                                       .isEmpty();
            }
        }

        /// The first offset an owner epoch of a partition served: the lineage entry CommitEpochStart appends.
        @Codec
        record PartitionEpochStart(OwnerEpoch epoch, long startOffset) {
            public static PartitionEpochStart partitionEpochStart(OwnerEpoch epoch, long startOffset) {
                return new PartitionEpochStart(epoch, startOffset);
            }
        }

        /// The node a new owner's move must fence before it may serve (I-4): the `activeOwner` it replaces. Not aether-stream's `FenceTarget`,
        /// which is the in-memory probe plan of the legacy ownership record; this one is committed state and its wire name carries the namespace.
        @Codec
        record FenceTarget(StorageId node) {
            public static FenceTarget fenceTarget(StorageId node) {
                return new FenceTarget(node);
            }
        }

        /// The committed metadata of one stream partition (spec 3.2, `PartitionMetaKey`): the appointed `owner`, the `activeOwner` (the owner of
        /// the last COMMITTED epoch start, D-1), the ISR, the placement, the epoch lineage and the fence target. `cf` is the partition's effective
        /// confirmation factor (A-STR-1 Q8). [LeaderAuthorized] and [TransitionFenced]: every step is a row of the one table in
        /// [PartitionMetaTransitions], the single enforcer of I-6, P-1, the strictly increasing epoch and `|isr| >= cf`.
        ///
        /// [VersionFenced]: `revision` advances by exactly one per write. The other components repeat (the ISR grows by a member, loses it, and
        /// is what it was), so a late duplicate of a step finds the value it was built on again; while the key exists the revision never comes
        /// back, and the applier refuses the duplicate. A first write is admitted at any revision, because there is none to follow.
        ///
        /// A restore installs a backed-up value unchanged, at the revision it was backed up with, although such a value is mostly no legal first
        /// write: the applier admits it into an absent key from a transaction that witnesses the restore decision, unless [#restoreRefusal] names
        /// a reason. A restored `|isr|` may be below `cf`.
        ///
        /// The fence holds only while the key exists: a removal followed by a first write is not fenced, so an old step would be admitted
        /// again. The only writer, `PartitionMetaWriter`, is not wired yet, and nothing removes this value. A future remover must remove it
        /// together with the stream definition, and a proposer must not re-stamp an old step over an absent key.
        record PartitionMetaValue(StorageId owner,
                                  StorageId activeOwner,
                                  OwnerEpoch epoch,
                                  Set<StorageId> isr,
                                  Set<StorageId> replicas,
                                  List<PartitionEpochStart> epochStarts,
                                  Option<FenceTarget> pendingFence,
                                  int cf,
                                  long revision) implements AetherValue, LeaderAuthorized, TransitionFenced, VersionFenced {
            public PartitionMetaValue {
                isr = Set.copyOf(isr);
                replicas = Set.copyOf(replicas);
                epochStarts = List.copyOf(epochStarts);
            }

            public static PartitionMetaValue partitionMetaValue(StorageId owner,
                                                                StorageId activeOwner,
                                                                OwnerEpoch epoch,
                                                                Set<StorageId> isr,
                                                                Set<StorageId> replicas,
                                                                List<PartitionEpochStart> epochStarts,
                                                                Option<FenceTarget> pendingFence,
                                                                int cf,
                                                                long revision) {
                return new PartitionMetaValue(owner,
                                              activeOwner,
                                              epoch,
                                              isr,
                                              replicas,
                                              epochStarts,
                                              pendingFence,
                                              cf,
                                              revision);
            }

            @Override
            public long fenceVersion() {
                return revision;
            }

            /// A committed value of another type cannot sit under the key; it is read as no value (a first write).
            @Override
            public boolean admitsFrom(Option<Object> committed) {
                return PartitionMetaTransitions.admits(committed.filter(PartitionMetaValue.class::isInstance)
                                                                .map(PartitionMetaValue.class::cast),
                                                       this);
            }

            /// Why a restore may not install this value, none when it may; see [PartitionMetaTransitions].
            @Override
            public Option<Cause> restoreRefusal() {
                return PartitionMetaTransitions.restoreRefusal(this);
            }

            /// Removal needs no state of this value: that a stream may be deleted is decided on its `StreamDefValue` (tombstoned), by the
            /// leader transaction that removes both. This value alone cannot tell.
            @Override
            public boolean admitsRemoval() {
                return true;
            }
        }

        /// How far the committed metadata of one partition has landed in the remote backup (#2981, `LandingMarkKey`): the term of the incarnation
        /// whose backup carried it and the [PartitionMetaValue#revision] that backup held. [LeaderAuthorized]: only a leader transaction writes it.
        /// [ScopedMonotonic] in the order `(term, revision)`: a mark of an older term, or of the same term at a lower revision, is refused; a newer
        /// term may carry a lower revision.
        ///
        /// A removal followed by a first write cannot lower it either: the mark is removed only when the metadata of its partition is gone or goes in
        /// the same transaction (`PresenceGuarded` on `LandingMarkKey`). No production code removes a partition's metadata. A removal of it must
        /// remove this value in the same transaction, or a mark stays behind for a partition that is gone.
        record LandingMarkValue(long term, long revision) implements AetherValue, LeaderAuthorized, ScopedMonotonic<Long> {
            public static LandingMarkValue landingMarkValue(long term, long revision) {
                return new LandingMarkValue(term, revision);
            }

            @Override
            public Long scope() {
                return term;
            }

            @Override
            public long watermark() {
                return revision;
            }
        }

        /// What one declaration of a partition's loss gave up (`DeclaredLossKey`): `givenUp`, the copies the operator named, and `startOffset`, where
        /// the new log begins, as in the [PartitionEpochStart] of the key's epoch. [LeaderAuthorized]. [TransitionFenced]: a write is admitted only
        /// while nothing is committed under the key, so a committed record is never replaced. A removal is admitted, and a later write then
        /// enters; after the stream is deleted, a later transaction of the catalog writer removes the record.
        record DeclaredLossValue(long startOffset, Set<StorageId> givenUp) implements AetherValue, LeaderAuthorized, TransitionFenced {
            public DeclaredLossValue {
                givenUp = Set.copyOf(givenUp);
            }

            public static DeclaredLossValue declaredLossValue(long startOffset, Set<StorageId> givenUp) {
                return new DeclaredLossValue(startOffset, givenUp);
            }

            @Override
            public boolean admitsFrom(Option<Object> committed) {
                return committed.isEmpty();
            }

            /// Every record is a legal first write, so a restore may install each.
            @Override
            public Option<Cause> restoreRefusal() {
                return Option.none();
            }

            /// Whether the stream is deleted is not known here: the leader transaction that removes the record witnesses it.
            @Override
            public boolean admitsRemoval() {
                return true;
            }
        }

        /// One cursor of one consumer group on one partition (spec 3.2, `CursorKey`). The order is `(rewindGen, offset)` (A-STR-1 Q7): a commit
        /// is admitted iff `rewindGen` is higher, or equal with an offset that is not lower; `ownerEpoch` is recorded lineage and takes no part in
        /// it. [ScopedMonotonic] carries that order into the applier. [AssignmentTokenBearing]: the token is `groupGeneration`, compared by lane
        /// K's `AssignmentGuarded` key with the token of the group's [Streams.ConsumerGroupValue] (A-STR-1 Q6).
        record CursorValue(long offset, OwnerEpoch ownerEpoch, long rewindGen, long updatedAtMs, long groupGeneration) implements AetherValue, ScopedMonotonic<Long>, AssignmentTokenBearing {
            public static CursorValue cursorValue(long offset,
                                                  OwnerEpoch ownerEpoch,
                                                  long rewindGen,
                                                  long updatedAtMs,
                                                  long groupGeneration) {
                return new CursorValue(offset, ownerEpoch, rewindGen, updatedAtMs, groupGeneration);
            }

            @Override
            public Long scope() {
                return rewindGen;
            }

            @Override
            public long watermark() {
                return offset;
            }

            @Override
            public Object guardToken() {
                return groupGeneration;
            }
        }

        /// How a consumer group consumes: declaratively (a slice declaration) or through a `StreamReader`.
        @Codec
        enum GroupKind {
            DECLARATIVE,
            READER,
            UNKNOWN
        }

        /// The consumer a partition of a group is assigned to.
        @Codec
        record GroupAssignment(NodeId consumer) {
            public static GroupAssignment groupAssignment(NodeId consumer) {
                return new GroupAssignment(consumer);
            }
        }

        /// The committed state of one consumer group (spec 3.2, `ConsumerGroupKey`). [VersionFenced]: `generation` advances by exactly one per
        /// write. [AssignmentTokenBearing]: the token is `generation`, the authority every cursor commit of the group is checked against
        /// (A-STR-1 Q6). [LeaderAuthorized]: only a leader transaction writes it.
        record ConsumerGroupValue(long generation, Map<Integer, GroupAssignment> assignments, GroupKind kind) implements AetherValue, VersionFenced, LeaderAuthorized, AssignmentTokenBearing {
            public ConsumerGroupValue {
                assignments = Map.copyOf(assignments);
            }

            public static Streams.ConsumerGroupValue consumerGroupValue(long generation,
                                                                        Map<Integer, GroupAssignment> assignments,
                                                                        GroupKind kind) {
                return new Streams.ConsumerGroupValue(generation, assignments, kind);
            }

            @Override
            public long fenceVersion() {
                return generation;
            }

            @Override
            public Object guardToken() {
                return generation;
            }
        }

        /// The content id of a checkpoint block: a SHA-256 digest held as its 32 bytes in four longs (big-endian words), so EVERY value of this
        /// type, including one decoded from the wire, is a well-formed id. A malformed frame is unrepresentable (parse, don't validate): the
        /// generated codec rebuilds the record through its canonical constructor and has no `Result` channel for a check there (ruling #3019),
        /// and none is needed, because no four longs are malformed. The only text entry is [#checkpointBlockId], which accepts exactly the form
        /// `BlockId.hexString()` emits: 64 lowercase hex digits. `BlockId` lives in the storage module, which this module does not depend on,
        /// and its `fromHex` accepts any even length and uppercase, so it is not reused.
        @Codec
        record CheckpointBlockId(long w0, long w1, long w2, long w3) {
            private static final Pattern SHA256_LOWER_HEX = Pattern.compile("^[0-9a-f]{64}$");

            private static final Fn1<Cause, String> NOT_A_BLOCK_ID = Causes.forOneValue("Checkpoint block id is not 64 lowercase hex digits: %s");

            public static Result<CheckpointBlockId> checkpointBlockId(String hex) {
                return Verify.ensure(hex, Verify.Is::matches, SHA256_LOWER_HEX, NOT_A_BLOCK_ID).map(CheckpointBlockId::ofValidHex);
            }

            /// The 64 lowercase hex digits; `checkpointBlockId(id.hex())` is `id`.
            public String hex() {
                var format = HexFormat.of();

                return format.toHexDigits(w0) + format.toHexDigits(w1) + format.toHexDigits(w2) + format.toHexDigits(w3);
            }

            private static CheckpointBlockId ofValidHex(String hex) {
                return new CheckpointBlockId(word(hex, 0), word(hex, 1), word(hex, 2), word(hex, 3));
            }

            private static long word(String hex, int index) {
                return HexFormat.fromHexDigitsToLong(hex, index * 16, index * 16 + 16);
            }
        }

        /// The durable fold checkpoint of one entity partition (spec 3.2, `EntityCheckpointKey`). `throughOffset` is the LAST offset folded into the
        /// block, `ownerEpoch` the epoch of that LAST FOLDED record, which need not be the writing owner's: the log can be lost and begun again under
        /// the same uid, and an offset alone does not say which of the two logs it counts. It is an [OwnerEpoch], as in [PartitionEpochStart], so the
        /// two compare directly.
        ///
        /// [ScopedMonotonic] in the order `(ownerEpoch, throughOffset)`: within one epoch the claim never regresses, because the retention floor
        /// reclaims the log below it; a later epoch may claim less, because its log may hold less; an earlier epoch is refused at any offset.
        ///
        /// `blockId` is the SHA-256 of the checkpoint block as a parsed
        /// [CheckpointBlockId], where the legacy [EntityFoldCheckpointValue] carries the hex text: a decoded value is therefore always a
        /// well-formed id.
        record EntityCheckpointValue(long throughOffset,
                                     OwnerEpoch ownerEpoch,
                                     CheckpointBlockId blockId,
                                     long timestampMs) implements AetherValue, ScopedMonotonic<OwnerEpoch> {
            public static EntityCheckpointValue entityCheckpointValue(long throughOffset,
                                                                      OwnerEpoch ownerEpoch,
                                                                      CheckpointBlockId blockId,
                                                                      long timestampMs) {
                return new EntityCheckpointValue(throughOffset, ownerEpoch, blockId, timestampMs);
            }

            @Override
            public OwnerEpoch scope() {
                return ownerEpoch;
            }

            @Override
            public long watermark() {
                return throughOffset;
            }
        }

        /// One reference-counting holder of a stream (spec 3.2, `StreamHolderKey`). [WitnessedRemoval]: only the writer of the current
        /// incarnation may remove it, so `holderVersion` is its fence version. [HolderBound] (C-K-HOLDER): `boundHolder` is the boot token the
        /// holder wrote under, and the fence against a removed node's late put is LIVE: `StreamHolderKey` is `HolderGuarded` on the node's
        /// `NodeRecordKey`, so the applier refuses a put bound to a token that is no longer the node record's `fenceHolder()` (A-STR-1 Q14,
        /// `seams.md#S9`). A value bound to none passes, as the `HolderGuarded` contract says.
        record StreamHolderValue(long acquiredAtMs, long holderVersion, Option<String> boundHolder) implements AetherValue, WitnessedRemoval, HolderBound {
            public static StreamHolderValue streamHolderValue(long acquiredAtMs,
                                                              long holderVersion,
                                                              Option<String> boundHolder) {
                return new StreamHolderValue(acquiredAtMs, holderVersion, boundHolder);
            }

            @Override
            public long fenceVersion() {
                return holderVersion;
            }
        }
    }
}
