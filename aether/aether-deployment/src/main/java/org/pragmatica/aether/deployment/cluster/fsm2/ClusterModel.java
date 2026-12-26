// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster.fsm2;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.artifact.ArtifactBase;
import org.pragmatica.aether.config.cluster.CommunityPlacement;
import org.pragmatica.aether.config.cluster.CommunityPolicy;
import org.pragmatica.aether.deployment.membership.committed.SuspicionTally;
import org.pragmatica.aether.slice.blueprint.BlueprintId;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.DeclaredRouteKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ActivationDirectiveValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.AdmissionEpochValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.AppBlueprintValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ArtifactJudgmentValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ClusterConfigValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.CommunityPlacementOperationValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.CommunityValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeclaredRouteValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeploymentApplyValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DirectiveReceiptValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DepartureCause;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeploymentOutcomeValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.Generation;
import org.pragmatica.aether.slice.kvstore.AetherValue.GovernorAnnouncementValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeDepartureValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodePlacementValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeRoutesValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ProcessIncarnation;
import org.pragmatica.aether.slice.kvstore.AetherValue.SchemaMigrationLockValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SchemaVersionValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceDesiredValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceGoal;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceObservedValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceTargetValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.VersionRoutingValue;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.LeaderValue;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;


/// The Active model of the cluster FSM (spec 3.3): every fact index, every derived index and every piece of
/// leader-local in-memory state.
///
/// **Ownership.** A model is owned by exactly one [ClusterFsm#step] call until that call returns it. `step` takes a
/// shallow [#copy] of the model it is given, mutates the copy's fields, and returns the copy. Every field holds an
/// immutable value ([PMap], [PSet], records, [Option]), so the model that was passed in is never touched and a model
/// that was returned is a stable value: a test may keep it, compare it, or step it twice.
///
/// The fields are package-private and written only by the handlers of this package; the public readers are for tests
/// and for the interpreter.
public final class ClusterModel {
    /// Counts the iterations of this model's maps (NT-78). `copy` gives the copy a meter of its own and rebinds its maps to it, so a
    /// step counts on the copy and never touches the meter the input model reads.
    ScanMeter scans = ScanMeter.scanMeter();
    // -- identity and clocks (R-3.1.3, R-3.1.4) --------------------------------------------------------------------
    long incarnation;
    long incarnationStart;
    Option<LeaderValue> leader = Option.none();
    boolean reconcileQueued;
    /// #3884: true for the dynamic extent of `Reconcile#run`. Not copied: a model that left a pass (or a step that threw inside one) starts the next step outside it.
    boolean inPass;
    boolean flushQueued;
    boolean auditDue;
    boolean joinWarningsDue;
    long txSeq;
    long genCounter;
    /// #3852: the last window number handed to a community state-change write (`ActivationWindow#write`); the numbers start at 1.
    long activationWrites;
    long tickCount;
    Seams seams = Seams.UNWIRED;
    /// Lane L5a: the committed node records and the membership state projected from them (see [MembershipSlice]).
    MembershipSlice membership = MembershipSlice.emptySlice();
    PSet<TimerId> timers = PSet.empty(scans);
    // -- blueprint-side fact indexes (CI-2) ------------------------------------------------------------------------
    PMap<BlueprintId, AppBlueprintValue> blueprints = PMap.empty(scans);
    PMap<Artifact, PSet<BlueprintId>> blueprintsByArtifact = PMap.empty(scans);
    PMap<ArtifactBase, BlueprintId> ownerByBase = PMap.empty(scans);
    PMap<ArtifactBase, SliceTargetValue> targets = PMap.empty(scans);
    PMap<ArtifactBase, VersionRoutingValue> routings = PMap.empty(scans);
    PMap<ArtifactBase, SliceTargetValue> pendingTargetPuts = PMap.empty(scans);
    /// CF-8: the tick at which each currently orphaned target was first observed (the 2-tick hysteresis), and the tick of the last scan.
    PMap<ArtifactBase, Long> orphanTargets = PMap.empty(scans);
    long orphanTargetScanTick = -1L;
    PMap<Artifact, AwaitedTarget> awaitedTargets = PMap.empty(scans);
    PMap<BlueprintId, Long> redriveAt = PMap.empty(scans);
    /// #3864: the attempt a refusal reindex brought into [#blueprints] that no put notification of the blueprint has delivered yet.
    PMap<BlueprintId, String> unnotifiedAttempts = PMap.empty(scans);
    /// #4395: the refused publish of each blueprint whose earlier value [#blueprints] keeps, until its apply is closed or a later publish is accepted.
    PMap<BlueprintId, AppBlueprintValue> refusedPublishes = PMap.empty(scans);
    /// R-4.1.7: the apply deadline clock of each open apply, this leader's monotonic readings.
    PMap<BlueprintId, Deadlines.ApplyClock> applyClocks = PMap.empty(scans);
    /// R-4.1.7: blueprints reported `apply-deadline-exceeded` whose episode is open, with the attempt it ended.
    PMap<BlueprintId, String> applyDeadlineWarned = PMap.empty(scans);
    PMap<Artifact, PSet<Artifact>> dependencies = PMap.empty(scans);
    PMap<Artifact, PSet<Artifact>> dependents = PMap.empty(scans);
    PMap<String, SchemaVersionValue> schemas = PMap.empty(scans);
    PMap<String, SchemaMigrationLockValue> schemaLocks = PMap.empty(scans);
    PMap<String, PSet<BlueprintId>> blockingSchemasByOwner = PMap.empty(scans);
    PMap<SlicePair, String> holdSignatures = PMap.empty(scans);
    /// D.6 rows 15/16: the held nodes of each artifact (the pairs of `holdSignatures`); `schema-hold` is raised with the artifact as its
    /// subject, so `schema-hold-cleared` is raised only when the last held node of the artifact leaves the hold.
    PMap<Artifact, PSet<NodeId>> heldByArtifact = PMap.empty(scans);
    /// The apply record of each application, open or ended; [#apply] answers for one version.
    PMap<ArtifactBase, DeploymentApplyValue> applies = PMap.empty(scans);
    PMap<BlueprintId, DeploymentOutcomeValue> outcomes = PMap.empty(scans);
    PMap<Artifact, ArtifactJudgmentValue> judgments = PMap.empty(scans);
    // -- slice-side fact and derived indexes (CI-3) ----------------------------------------------------------------
    PMap<SlicePair, SliceDesiredValue> desired = PMap.empty(scans);
    PMap<NodeId, PSet<Artifact>> desiredByNode = PMap.empty(scans);
    PMap<Artifact, PSet<NodeId>> desiredByArtifact = PMap.empty(scans);
    PMap<ArtifactBase, PSet<Artifact>> versionsByBase = PMap.empty(scans);
    PMap<SlicePair, SliceObservedValue> observed = PMap.empty(scans);
    PMap<NodeId, PSet<Artifact>> observedByNode = PMap.empty(scans);
    PMap<Artifact, PSet<NodeId>> observedByArtifact = PMap.empty(scans);
    PSet<SlicePair> stray = PSet.empty(scans);
    PSet<SlicePair> divergent = PSet.empty(scans);
    PSet<SlicePair> failedPairs = PSet.empty(scans);
    PSet<SlicePair> unloadedDesired = PSet.empty(scans);
    PMap<SlicePair, GoalIntent> goalIntents = PMap.empty(scans);
    PMap<Artifact, ArtifactIntent> artifactIntents = PMap.empty(scans);
    PMap<SlicePair, PendingGoal> pendingGoals = PMap.empty(scans);
    PMap<Artifact, PSet<NodeId>> pendingByArtifact = PMap.empty(scans);
    PMap<NodeId, PSet<Artifact>> pendingByNode = PMap.empty(scans);
    PMap<SlicePair, Long> seenAt = PMap.empty(scans);
    PMap<SlicePair, Long> transitionedAt = PMap.empty(scans);
    PMap<SlicePair, ReissueMark> reissues = PMap.empty(scans);
    PMap<SlicePair, Long> retryAt = PMap.empty(scans);
    PMap<Artifact, Integer> imbalancedTicks = PMap.empty(scans);
    PSet<NodeId> drainLoops = PSet.empty(scans);
    /// When the loop of a draining node started (leader wall ms); the entry goes with the loop. Leader memory: a new leader counts the deadline
    /// again from its own start of the loop (`Drains.overdue`).
    PMap<NodeId, Long> drainStarted = PMap.empty(scans);
    /// The replacement a drain placed for an original on a draining node (key: the original); an entry goes with the loop of its node. Leader
    /// memory: a new leader does not know the replacements placed before it (`Drains.heldOld`).
    PMap<SlicePair, SlicePair> drainReplacements = PMap.empty(scans);
    // -- membership-side state (CI-4..CI-9, CI-15) -----------------------------------------------------------------
    PMap<NodeId, ActivationDirectiveValue> directives = PMap.empty(scans);
    PMap<SlicePair, NodeRoutesValue> routes = PMap.empty(scans);
    PMap<NodeId, PSet<Artifact>> routesByNode = PMap.empty(scans);
    /// #3389: the nodes that publish routes for each artifact: the evidence of the `Declared` -> `Published` flip (`Routes`).
    PMap<Artifact, PSet<NodeId>> routesByArtifact = PMap.empty(scans);
    /// #3389: the committed declared-route rows by their own key, the keys of each artifact, and the artifacts each blueprint owns rows
    /// for. Written only by the leader (`Routes`); the mirror of the rows is the `expected` of every route mutation and guard.
    PMap<DeclaredRouteKey, DeclaredRouteValue> declaredRoutes = PMap.empty(scans);
    PMap<Artifact, PSet<DeclaredRouteKey>> declaredByArtifact = PMap.empty(scans);
    PMap<BlueprintId, PSet<Artifact>> declaredByOwner = PMap.empty(scans);
    /// #1337 (R-CF.15): the committed node-scoped topic rows (`TopicSubscriptionKey`, `TopicPublisherKey`) by their own key, and the keys of
    /// each node's rows, so a departure removes a departed node's rows at their exact values.
    PMap<AetherKey, AetherValue> topicRows = PMap.empty(scans);
    PMap<NodeId, PSet<AetherKey>> topicRowsByNode = PMap.empty(scans);
    PMap<NodeId, NodePlacementValue> nodePlacements = PMap.empty(scans);
    PMap<String, CommunityPlacementOperationValue> placementOps = PMap.empty(scans);
    Option<ClusterConfigValue> clusterConfig = Option.none();
    /// R-CF.16..18 (#241): the `[community_policy]` of the committed cluster config, parsed once per indexed config; none when the config
    /// carries none (or does not parse). `CommunityPolicies.current` falls back to the node-level sizing.
    Option<CommunityPolicy> communityPolicy = Option.none();
    /// B-070: the `[community.<id>]` placement policies of the committed cluster config, parsed once per indexed config; empty when the
    /// config carries none (or does not parse). The worker community choice reads them (`Directory.place`).
    Map<String, CommunityPlacement> communityPlacements = Map.of();
    PMap<NodeId, Long> admittedAt = PMap.empty(scans);
    PMap<String, PSet<NodeId>> assignedByCommunity = PMap.empty(scans);
    PMap<String, CommunityValue> communities = PMap.empty(scans);
    PMap<String, GovernorAnnouncementValue> rosters = PMap.empty(scans);
    PMap<NodeId, Integer> rosterCount = PMap.empty(scans);
    PMap<String, Long> announcementSeenAt = PMap.empty(scans);
    PMap<NodeId, Admission> admissions = PMap.empty(scans);
    PMap<NodeId, NodeDepartureValue> records = PMap.empty(scans);
    /// #3828 (design 3.3): the committed directive receipts by node id, a cache of the KV that `Rebuild`, the notifications and a refusal fill. Nothing in
    /// the model decides from it yet.
    PMap<NodeId, DirectiveReceiptValue> receipts = PMap.empty(scans);
    /// #4226 I-EPOCH (design 3.7): the committed admission epoch high-water, a cache of the one `AdmissionEpochKey` that `Rebuild`, the
    /// notifications and a refusal fill. The admission draft expects it, so a draft never expects a stale value once a commit is indexed.
    Option<AdmissionEpochValue> highWater = Option.none();
    /// R-2.11: ids this leader observed joining **after** its `Rebuild` (a join input, C11f, or core liveness). Empty at `Rebuild`: the
    /// seed never supersedes a committed DEPARTED (D-4 (ii)).
    PSet<NodeId> joined = PSet.empty(scans);
    /// R-2.11 (H-1): the non-STALE DEPARTED records present in the `Rebuild` snapshot; an id leaves the set when its record changes.
    PSet<NodeId> inherited = PSet.empty(scans);
    /// R-2.11 (b): when each core of `coreView` was first listed, in the leader-local monotonic clock; `Liveness`.
    PMap<NodeId, Long> livenessSince = PMap.empty(scans);
    /// R-2.11 (G-4): cores whose current listing a removal input has broken; they accrue liveness only after a sample that does not list them.
    PSet<NodeId> livenessVetoed = PSet.empty(scans);
    /// A `SeamsRefreshed` sample was taken after `Rebuild` (R-2.11): the `localAlive` view of the `Rebuild` snapshot is not C11f evidence
    /// `[guess: a flag set by the first sample is the mechanism for "a sample taken after Rebuild"; the spec fixes none]`.
    boolean sampledAfterRebuild;
    PSet<NodeId> departed = PSet.empty(scans);
    PMap<NodeId, PendingDeparture> departing = PMap.empty(scans);
    /// The slots of workers declared Dead that no goal may fill yet (#3374, [Holds]); by time, so it survives the removal of the record.
    PMap<NodeId, Holds.Hold> departureHolds = PMap.empty(scans);
    PMap<NodeId, PendingJoin> pendingJoins = PMap.empty(scans);
    /// NT-88 J9 test hook: ids whose joins are treated as matching no row. Under MQ-4 no enumerated combination reaches J9, so a test injects
    /// one here. Production code never writes it `[guess: a model field set by tests is the shape of "a test hook"; the spec fixes none]`.
    PSet<NodeId> unforeseenJoins = PSet.empty(scans);
    PMap<NodeId, PSet<Artifact>> unresponsiveByNode = PMap.empty(scans);
    PMap<NodeId, Long> absentSince = PMap.empty(scans);
    PSet<String> unjudgeableWarned = PSet.empty(scans);
    PSet<String> suppressedWarned = PSet.empty(scans);
    /// R-CF.17 (#241): the sources a refused derived-community join was reported for (`community-growth-blocked`); an admission for the
    /// source removes it and raises the recovery. The serialized half of the legacy admission ledger: its in-flight half is the DIRECTIVE
    /// drafts themselves (`Directory.inFlightByCommunity`).
    PSet<String> growthBlocked = PSet.empty(scans);
    /// D.6 row 22: workers reported `worker-no-community-policy` whose episode is open.
    PSet<NodeId> noPolicyWarned = PSet.empty(scans);
    /// D.6 row 13: nodes whose pending join was reported `join-unmatched` and whose episode is open (the tick's re-arm of the WARN does not
    /// end it).
    PSet<NodeId> unmatchedWarned = PSet.empty(scans);
    /// D.6 row 10: artifacts reported `invalid-placement` whose episode is open (the warning is raised once per episode).
    PSet<Artifact> invalidPlacementWarned = PSet.empty(scans);
    /// #3815: targets reported `placement-audience-empty` whose episode is open (raised once per episode; one episode per target base).
    PSet<ArtifactBase> emptyAudienceWarned = PSet.empty(scans);
    /// #3815, #3852: per community, the window of its pending state-change write (`ActivationWindow`: the write it belongs to, the edge it
    /// writes, the monotonic time (ns) until which it counts as in flight). Opened by `Communities.run` when it first drafts that edge (now plus
    /// the submission-expiry bound) and stamped on the draft; a draft for another edge replaces it. Closed early by `Outbox` only when the
    /// refused or failed submission carries THE window's write number; removed when the committed state matches the evaluated one. A redraft
    /// of the same write never moves it, so a write lost again and again does not stay in flight past the first bound. `Placement` reads it
    /// only for the community's ACTIVE write; nothing else does.
    PMap<String, ActivationWindow> activationDeadline = PMap.empty(scans);
    /// D.6 row 14: artifacts reported `retry-exhausted-unsettled` whose episode is open.
    PSet<Artifact> retryExhaustedWarned = PSet.empty(scans);
    /// D.6 row 17: datasources reported `schema-status-unknown` whose episode is open.
    PSet<String> schemaUnknownWarned = PSet.empty(scans);
    /// #2773: datasources reported `schema-migration-stalled` whose episode is open.
    PSet<String> schemaStalledWarned = PSet.empty(scans);
    /// #2773: when this leader last dispatched or reset the migration of a datasource (wall clock). Leader-local, not committed; empty at `Rebuild`.
    PMap<String, Long> schemaDispatchedAt = PMap.empty(scans);
    /// D.6 row 20: condemned stray instances reported `stray-instance`, until their observed row disappears, as the nodes of each artifact
    /// (the warning's subject): `stray-instance-removed` is raised only when the last condemned instance of the artifact is gone.
    PMap<Artifact, PSet<NodeId>> strayWarned = PMap.empty(scans);
    /// D.6 rows 18/19: why the exclusion of an artifact's node was last cleared by this leader (an expiry, or its subject leaving); the
    /// `slice-unresponsive-expired` raised when the artifact's committed exclusions reach none carries it.
    PMap<Artifact, String> exclusionEndReasons = PMap.empty(scans);
    /// R-CF.17 parity (LEGACY `CommunityAdmissionLedger`): the refused WORKER assignment commits of each worker, in a row.
    PMap<NodeId, Integer> assignmentRefusals = PMap.empty(scans);
    /// R-CF.17 parity: workers reported `community-assignment-unplaced` and not yet placed.
    PSet<NodeId> unplacedWarned = PSet.empty(scans);
    /// Datasources whose FAILED record was committed while suspended: announced once on the resume (`Schemas.announceWithheld`).
    PSet<String> withheldBlocked = PSet.empty(scans);
    /// #2834: the mirror of the committed open set of the leader-local families (`FsmWarningKey`), as this leader last saw it committed.
    /// #3274: no row is ever removed; a closed row (`open` false) is "no warning".
    PMap<AetherKey.FsmWarningKey, AetherValue.FsmWarningValue> warningRows = PMap.empty(scans);
    /// #2834: a step raised or closed a warning of a leader-local family, a row was indexed, or a write of the open set did not land: the
    /// next flush compares the open sets with `warningRows` (`Warnings.draft`).
    boolean warningsDirty;
    /// #3274: the opener text of each held key: set by a passing opener (`Warnings.raise`) and by a row that leaves the key held; dropped
    /// when the key closes by any path. Read when an open row is drafted.
    PMap<AetherKey.FsmWarningKey, String> openText = PMap.empty(scans);
    /// #3274: the recovery text of a key: set by a passing recovery (`Warnings.raise`) and by a refused hold; read when the close is
    /// drafted; dropped when a closed row of the key is indexed or the key re-opens.
    PMap<AetherKey.FsmWarningKey, String> closeText = PMap.empty(scans);
    /// #3274: this incarnation's evidence: the polarity of the latest raise for each (key, member) since `Rebuild` (true = open). Rows never
    /// change it (`Warnings`, rule O); `Rebuild` starts from an empty model, so it starts empty.
    PMap<Warnings.Member, Boolean> fresh = PMap.empty(scans);
    // -- failure departures ------------------------------------------------------------------------------------------
    /// The suspicion reports held. `Rebuild` starts it empty and never seeds it from `Snapshot.dead`: a new leader departs nobody on its
    /// own verdict, only on reports received in its own tenure.
    SuspicionTally suspicions = SuspicionTally.emptyTally();
    /// The node whose unplanned departure this leader has submitted and not yet seen end; while present no other is submitted (`Suspicions`).
    Option<NodeId> unplannedInFlight = Option.none();
    // -- the write side (5.7) --------------------------------------------------------------------------------------
    PMap<String, Submitted> submitted = PMap.empty(scans);
    List<TxDraft> outbox = List.of();
    List<TxDraft> parked = List.of();
    List<Map.Entry<Artifact, JudgmentOp>> parkedOps = List.of();

    ClusterModel() {}

    /// A shallow copy: every field is an immutable value, so the copy shares everything with the original; the maps are rebound to the
    /// copy's own scan meter (O(1) each, structure is shared).
    ClusterModel copy() {
        var c = new ClusterModel();
        var meter = c.scans;

        c.incarnation = incarnation;
        c.incarnationStart = incarnationStart;
        c.leader = leader;
        c.reconcileQueued = reconcileQueued;
        c.flushQueued = flushQueued;
        c.auditDue = auditDue;
        c.joinWarningsDue = joinWarningsDue;
        c.txSeq = txSeq;
        c.genCounter = genCounter;
        c.activationWrites = activationWrites;
        c.tickCount = tickCount;
        c.seams = seams;
        c.membership = membership;
        c.timers = timers.rebound(meter);
        c.blueprints = blueprints.rebound(meter);
        c.unnotifiedAttempts = unnotifiedAttempts.rebound(meter);
        c.refusedPublishes = refusedPublishes.rebound(meter);
        c.blueprintsByArtifact = blueprintsByArtifact.rebound(meter);
        c.ownerByBase = ownerByBase.rebound(meter);
        c.targets = targets.rebound(meter);
        c.routings = routings.rebound(meter);
        c.pendingTargetPuts = pendingTargetPuts.rebound(meter);
        c.orphanTargets = orphanTargets.rebound(meter);
        c.orphanTargetScanTick = orphanTargetScanTick;
        c.awaitedTargets = awaitedTargets.rebound(meter);
        c.redriveAt = redriveAt.rebound(meter);
        c.applyClocks = applyClocks.rebound(meter);
        c.applyDeadlineWarned = applyDeadlineWarned.rebound(meter);
        c.dependencies = dependencies.rebound(meter);
        c.dependents = dependents.rebound(meter);
        c.schemas = schemas.rebound(meter);
        c.schemaLocks = schemaLocks.rebound(meter);
        c.blockingSchemasByOwner = blockingSchemasByOwner.rebound(meter);
        c.holdSignatures = holdSignatures.rebound(meter);
        c.heldByArtifact = heldByArtifact.rebound(meter);
        c.applies = applies.rebound(meter);
        c.outcomes = outcomes.rebound(meter);
        c.judgments = judgments.rebound(meter);
        c.desired = desired.rebound(meter);
        c.desiredByNode = desiredByNode.rebound(meter);
        c.desiredByArtifact = desiredByArtifact.rebound(meter);
        c.versionsByBase = versionsByBase.rebound(meter);
        c.observed = observed.rebound(meter);
        c.observedByNode = observedByNode.rebound(meter);
        c.observedByArtifact = observedByArtifact.rebound(meter);
        c.stray = stray.rebound(meter);
        c.divergent = divergent.rebound(meter);
        c.failedPairs = failedPairs.rebound(meter);
        c.unloadedDesired = unloadedDesired.rebound(meter);
        c.goalIntents = goalIntents.rebound(meter);
        c.artifactIntents = artifactIntents.rebound(meter);
        c.pendingGoals = pendingGoals.rebound(meter);
        c.pendingByArtifact = pendingByArtifact.rebound(meter);
        c.pendingByNode = pendingByNode.rebound(meter);
        c.seenAt = seenAt.rebound(meter);
        c.transitionedAt = transitionedAt.rebound(meter);
        c.reissues = reissues.rebound(meter);
        c.retryAt = retryAt.rebound(meter);
        c.imbalancedTicks = imbalancedTicks.rebound(meter);
        c.drainLoops = drainLoops.rebound(meter);
        c.drainStarted = drainStarted.rebound(meter);
        c.drainReplacements = drainReplacements.rebound(meter);
        c.directives = directives.rebound(meter);
        c.routes = routes.rebound(meter);
        c.routesByNode = routesByNode.rebound(meter);
        c.routesByArtifact = routesByArtifact.rebound(meter);
        c.declaredRoutes = declaredRoutes.rebound(meter);
        c.declaredByArtifact = declaredByArtifact.rebound(meter);
        c.declaredByOwner = declaredByOwner.rebound(meter);
        c.topicRows = topicRows.rebound(meter);
        c.topicRowsByNode = topicRowsByNode.rebound(meter);
        c.nodePlacements = nodePlacements.rebound(meter);
        c.placementOps = placementOps.rebound(meter);
        c.clusterConfig = clusterConfig;
        c.communityPolicy = communityPolicy;
        c.communityPlacements = communityPlacements;
        c.admittedAt = admittedAt.rebound(meter);
        c.assignedByCommunity = assignedByCommunity.rebound(meter);
        c.communities = communities.rebound(meter);
        c.rosters = rosters.rebound(meter);
        c.rosterCount = rosterCount.rebound(meter);
        c.announcementSeenAt = announcementSeenAt.rebound(meter);
        c.admissions = admissions.rebound(meter);
        c.records = records.rebound(meter);
        c.receipts = receipts.rebound(meter);
        c.highWater = highWater;
        c.joined = joined.rebound(meter);
        c.inherited = inherited.rebound(meter);
        c.livenessSince = livenessSince.rebound(meter);
        c.livenessVetoed = livenessVetoed.rebound(meter);
        c.sampledAfterRebuild = sampledAfterRebuild;
        c.departed = departed.rebound(meter);
        c.departing = departing.rebound(meter);
        c.departureHolds = departureHolds.rebound(meter);
        c.pendingJoins = pendingJoins.rebound(meter);
        c.unforeseenJoins = unforeseenJoins.rebound(meter);
        c.unresponsiveByNode = unresponsiveByNode.rebound(meter);
        c.absentSince = absentSince.rebound(meter);
        c.unjudgeableWarned = unjudgeableWarned.rebound(meter);
        c.suppressedWarned = suppressedWarned.rebound(meter);
        c.growthBlocked = growthBlocked.rebound(meter);
        c.noPolicyWarned = noPolicyWarned.rebound(meter);
        c.unmatchedWarned = unmatchedWarned.rebound(meter);
        c.invalidPlacementWarned = invalidPlacementWarned.rebound(meter);
        c.emptyAudienceWarned = emptyAudienceWarned.rebound(meter);
        c.activationDeadline = activationDeadline.rebound(meter);
        c.retryExhaustedWarned = retryExhaustedWarned.rebound(meter);
        c.schemaUnknownWarned = schemaUnknownWarned.rebound(meter);
        c.schemaStalledWarned = schemaStalledWarned.rebound(meter);
        c.schemaDispatchedAt = schemaDispatchedAt.rebound(meter);
        c.strayWarned = strayWarned.rebound(meter);
        c.exclusionEndReasons = exclusionEndReasons.rebound(meter);
        c.assignmentRefusals = assignmentRefusals.rebound(meter);
        c.unplacedWarned = unplacedWarned.rebound(meter);
        c.withheldBlocked = withheldBlocked.rebound(meter);
        c.warningRows = warningRows.rebound(meter);
        c.warningsDirty = warningsDirty;
        c.openText = openText.rebound(meter);
        c.closeText = closeText.rebound(meter);
        c.fresh = fresh.rebound(meter);
        c.suspicions = suspicions;
        c.unplannedInFlight = unplannedInFlight;
        c.submitted = submitted.rebound(meter);
        c.outbox = outbox;
        c.parked = parked;
        c.parkedOps = parkedOps;

        return c;
    }

    // -- readers ---------------------------------------------------------------------------------------------------
    public long incarnation() {
        return incarnation;
    }

    public Option<LeaderValue> leader() {
        return leader;
    }

    public Seams seams() {
        return seams;
    }

    public MembershipSlice membership() {
        return membership;
    }

    public Option<SliceDesiredValue> desired(SlicePair pair) {
        return desired.get(pair);
    }

    public Option<SliceObservedValue> observed(SlicePair pair) {
        return observed.get(pair);
    }

    public Option<NodeDepartureValue> record(NodeId node) {
        return records.get(node);
    }

    public boolean isDeparted(NodeId node) {
        return departed.contains(node);
    }

    public boolean isDeparting(NodeId node) {
        return departing.containsKey(node);
    }

    public Option<ArtifactJudgmentValue> judgment(Artifact artifact) {
        return judgments.get(artifact);
    }

    public Option<Admission> admission(NodeId node) {
        return admissions.get(node);
    }

    public Option<Long> absentSince(NodeId node) {
        return absentSince.get(node);
    }

    /// The apply record of the application `id` is a version of, when that record names `id` itself.
    public Option<DeploymentApplyValue> apply(BlueprintId id) {
        return applies.get(id.base())
                      .filter(apply -> apply.blueprintId()
                                            .equals(id));
    }

    public boolean hasStray(SlicePair pair) {
        return stray.contains(pair);
    }

    public boolean hasPendingGoal(SlicePair pair) {
        return pendingGoals.containsKey(pair);
    }

    public int submittedCount() {
        return submitted.size();
    }

    /// The goal a pair is heading to: the in-flight goal while one is pending, else the committed one (R-2.6).
    public Option<SliceGoal> effectiveGoal(SlicePair pair) {
        return pendingGoals.get(pair)
                           .map(PendingGoal::goal)
                           .orElse(() -> desired.get(pair)
                                                .map(SliceDesiredValue::goal));
    }

    // -- value types of the model ----------------------------------------------------------------------------------
    /// A goal submitted and not yet answered (the model's `pendingGoals`, M-3): it counts as placed until its
    /// transaction settles or its desired key arrives.
    public record PendingGoal(SliceGoal goal, Generation generation) {}

    /// How a goal intent is written (R-1.6.1).
    public enum GoalMode {
        /// A fresh generation, greater than any seen.
        FRESH,
        /// An adoption of an observed row: the generation is the row's own `forGeneration` (R-3.3.11).
        ADOPT,
        /// An identical re-issue: the same value, expecting itself (C2).
        REISSUE
    }

    /// A goal the handlers intend to write at the end of the drain, with the generation allocated for it at decision
    /// time. `guard` is the observed value the decision was derived from (R-5.7.1 (d)); `why` names the cause for audit.
    public record GoalIntent(SliceGoal goal,
                             GoalMode mode,
                             Generation generation,
                             Option<SliceObservedValue> guard,
                             String why,
                             List<RoutedEvent> routed) {
        public GoalIntent {
            routed = List.copyOf(routed);
        }
    }

    /// A goal write that rides an artifact's transaction (a retraction or a failure's UNLOADED, R-5.7.4).
    public record GoalWrite(SlicePair pair, SliceGoal goal, Generation generation, Option<SliceObservedValue> guard) {}

    /// What the handlers of one drain intend for one artifact (R-4.2.2, R-5.7.4): the judgment operations, folded into
    /// one mutation at the flush, the goal writes that ride the same transaction, and extra mutations (the BEST_EFFORT
    /// outcome merge, 4.4) built from the mirror when decided.
    public record ArtifactIntent(List<JudgmentOp> ops,
                                 List<GoalWrite> goals,
                                 List<KVCommand.Mutation<AetherKey, AetherValue>> extras,
                                 List<RoutedEvent> routed) {
        public ArtifactIntent {
            ops = List.copyOf(ops);
            goals = List.copyOf(goals);
            extras = List.copyOf(extras);
            routed = List.copyOf(routed);
        }

        public ArtifactIntent(List<JudgmentOp> ops,
                              List<GoalWrite> goals,
                              List<KVCommand.Mutation<AetherKey, AetherValue>> extras) {
            this(ops, goals, extras, List.of());
        }

        public static ArtifactIntent none() {
            return new ArtifactIntent(List.of(), List.of(), List.of());
        }

        public ArtifactIntent withRouted(RoutedEvent event) {
            var next = new ArrayList<>(routed);

            next.add(event);

            return new ArtifactIntent(ops, goals, extras, next);
        }

        public ArtifactIntent withOp(JudgmentOp op) {
            var next = new ArrayList<>(ops);

            next.add(op);

            return new ArtifactIntent(next, goals, extras, routed);
        }

        public ArtifactIntent withGoal(GoalWrite goal) {
            var next = new ArrayList<>(goals);

            next.add(goal);

            return new ArtifactIntent(ops, next, extras, routed);
        }

        public ArtifactIntent withoutGoalsOf(NodeId node) {
            return new ArtifactIntent(ops,
                                      goals.stream().filter(goal -> !goal.pair()
                                                                         .node()
                                                                         .equals(node)).toList(),
                                      extras,
                                      routed);
        }

        public ArtifactIntent withExtra(KVCommand.Mutation<AetherKey, AetherValue> extra) {
            var next = new ArrayList<>(extras);

            next.add(extra);

            return new ArtifactIntent(ops, goals, next, routed);
        }
    }

    /// The thresholds of 6.1 already acted on for a pair at a generation (at most once per threshold per pair
    /// and generation).
    public record ReissueMark(Generation generation, int level) {}

    /// A C17 / C17s that was submitted and is not yet resolved (R-4.3.0): the record value it expects, the
    /// leader's OWN admission of the node (its token may be unknown; the record's token is merged into each draft and never kept here, #4226
    /// I-EPOCH), whether it was inferred, and when it started. `inFlightEpoch` is the epoch of an admission write that was in
    /// flight when the departure was decided (0 when none): the removal is ordered after that join, so an ADMITTED record of that epoch is
    /// the admission this departure ends, never one that makes it obsolete `[guess: the mailbox order of a join and a later removal,
    /// R-4.3.0 "within one leader incarnation", applied to a join whose write has not committed yet]`.
    public record PendingDeparture(Admission admission,
                                   Option<NodeDepartureValue> expected,
                                   Option<DepartureCause> cause,
                                   boolean inferred,
                                   long sinceMono,
                                   long inFlightEpoch) {
        /// The epoch this departure ends (R-4.3.0): `epochOf(n)` at the decision, or that of the admission in flight then.
        public long epoch() {
            return Math.max(Departures.epochOf(expected), inFlightEpoch);
        }

        /// The same departure once a removal input with `cause` arrived for the node: it is no longer an inference.
        PendingDeparture asRemoval(DepartureCause cause) {
            return new PendingDeparture(admission, expected, Option.some(cause), false, sinceMono, inFlightEpoch);
        }
    }

    /// A join the join table could not place (J7, J9): re-evaluated on the next membership input for the node, on a
    /// record change, and on every tick.
    ///
    /// `warned`: the `join-unmatched` WARN (J9) of the current unmatched episode was emitted. The episode ends with the pending entry
    /// (a match, a departure, a new join input); the tick re-arms it (`Joins.retryPending`).
    public record PendingJoin(boolean worker, Admission admission, boolean warned) {
        public PendingJoin(boolean worker, Admission admission) {
            this(worker, admission, false);
        }

        PendingJoin unwarned() {
            return new PendingJoin(worker, admission, false);
        }

        PendingJoin asWarned() {
            return new PendingJoin(worker, admission, true);
        }
    }

    /// The state of the awaited-target watch of one slice (#1109, B-036).
    public record AwaitedTarget(long sinceMs, boolean warned, long lastResubmitMs) {}

    /// What a transaction in flight was, so that its settlement can be handled by kind (5.7, 6.2).
    public enum SubmitKind {
        GOALS,
        FAILURE,
        TARGETS,
        BLUEPRINT_REMOVAL,
        ROUTES,
        DEPARTURE,
        INFERRED_DEPARTURE,
        ADMISSION,
        CLEANUP,
        DIRECTIVE_REMOVAL,
        SUCCEEDED,
        ROLLBACK,
        STRAY,
        GC,
        DIRECTIVE,
        COMMUNITY,
        SCHEMA,
        OUTCOME,
        ORPHAN,
        ORPHAN_TARGET,
        STALE_MARK,
        /// A topic row or a slice row of a node no departure record covers (`DepartureFlow.sweepStaleRows`).
        STALE_TOPIC_ROW,
        DIVERGENCE,
        WARNINGS,
        /// Lane L5a: the one transaction of a membership step (see [MembershipSlice]).
        MEMBERSHIP
    }

    /// Where a queued draft came from, so that the counter at submit (`Outbox.submitOne`) tells a first submission from an unbudgeted resubmission
    /// (R-5.7.2, C-4152-1): the 7.1 budget counts `submitted` only.
    public enum Provenance {
        /// Derived by a handler (a first submission, or a re-derivation of R-5.7.2, which is budgeted): `outcome=submitted`.
        DERIVED("submitted"),
        /// Requeued unchanged after a refusal under this node's own stale witness (`Outbox.routeRefusal`): `outcome=resubmitted_witness_stale`.
        WITNESS_STALE("resubmitted_witness_stale");
        private final String outcome;
        Provenance(String outcome) {
            this.outcome = outcome;
        }
        /// The `outcome` tag of `aether_deployment_fsm_submissions_total` a submission of this provenance is counted under.
        public String outcome() {
            return outcome;
        }
    }

    /// One transaction the handlers intend to submit at the end of the drain (R-5.7.4): its kind, its primary key,
    /// its mutations, its read guards, the pairs and node it concerns (for the per-pair re-derivation of R-5.7.2), the
    /// number of times it has been submitted, and the events to route when it is accepted. A CLEANUP draft also keeps the
    /// [RetirementUnit] it was built with (#3828), beside its rows. Its [Provenance] says whether submitting it is a first
    /// submission; a draft rebuilt from new mutations (a merge into a queued draft) is [Provenance#DERIVED] again.
    public record TxDraft(SubmitKind kind,
                          AetherKey key,
                          List<KVCommand.Mutation<AetherKey, AetherValue>> mutations,
                          List<KVCommand.ReadWitness<AetherKey>> guards,
                          Set<SlicePair> pairs,
                          Option<NodeId> node,
                          int attempt,
                          List<RoutedEvent> onAccepted,
                          List<JudgmentOp> eventOps,
                          long window,
                          Option<RetirementUnit> unit,
                          Provenance provenance) {
        public TxDraft {
            mutations = List.copyOf(mutations);
            guards = List.copyOf(guards);
            pairs = Set.copyOf(pairs);
            onAccepted = List.copyOf(onAccepted);
            eventOps = List.copyOf(eventOps);
        }

        public TxDraft(SubmitKind kind,
                       AetherKey key,
                       List<KVCommand.Mutation<AetherKey, AetherValue>> mutations,
                       List<KVCommand.ReadWitness<AetherKey>> guards,
                       Set<SlicePair> pairs,
                       Option<NodeId> node,
                       int attempt,
                       List<RoutedEvent> onAccepted) {
            this(kind,
                 key,
                 mutations,
                 guards,
                 pairs,
                 node,
                 attempt,
                 onAccepted,
                 List.of(),
                 0L,
                 Option.none(),
                 Provenance.DERIVED);
        }

        public TxDraft(SubmitKind kind,
                       AetherKey key,
                       List<KVCommand.Mutation<AetherKey, AetherValue>> mutations,
                       List<KVCommand.ReadWitness<AetherKey>> guards,
                       Set<SlicePair> pairs,
                       Option<NodeId> node,
                       int attempt,
                       List<RoutedEvent> onAccepted,
                       List<JudgmentOp> eventOps) {
            this(kind,
                 key,
                 mutations,
                 guards,
                 pairs,
                 node,
                 attempt,
                 onAccepted,
                 eventOps,
                 0L,
                 Option.none(),
                 Provenance.DERIVED);
        }

        public TxDraft(SubmitKind kind,
                       AetherKey key,
                       List<KVCommand.Mutation<AetherKey, AetherValue>> mutations,
                       List<KVCommand.ReadWitness<AetherKey>> guards,
                       Set<SlicePair> pairs,
                       Option<NodeId> node,
                       int attempt,
                       List<RoutedEvent> onAccepted,
                       List<JudgmentOp> eventOps,
                       long window,
                       Option<RetirementUnit> unit) {
            this(kind,
                 key,
                 mutations,
                 guards,
                 pairs,
                 node,
                 attempt,
                 onAccepted,
                 eventOps,
                 window,
                 unit,
                 Provenance.DERIVED);
        }

        public static TxDraft draft(SubmitKind kind,
                                    AetherKey key,
                                    List<KVCommand.Mutation<AetherKey, AetherValue>> mutations) {
            return new TxDraft(kind, key, mutations, List.of(), Set.of(), Option.none(), 0, List.of());
        }

        public TxDraft withGuards(List<KVCommand.ReadWitness<AetherKey>> value) {
            return new TxDraft(kind,
                               key,
                               mutations,
                               value,
                               pairs,
                               node,
                               attempt,
                               onAccepted,
                               eventOps,
                               window,
                               unit,
                               provenance);
        }

        public TxDraft withPairs(Set<SlicePair> value) {
            return new TxDraft(kind,
                               key,
                               mutations,
                               guards,
                               value,
                               node,
                               attempt,
                               onAccepted,
                               eventOps,
                               window,
                               unit,
                               provenance);
        }

        public TxDraft withNode(NodeId value) {
            return new TxDraft(kind,
                               key,
                               mutations,
                               guards,
                               pairs,
                               Option.some(value),
                               attempt,
                               onAccepted,
                               eventOps,
                               window,
                               unit,
                               provenance);
        }

        public TxDraft withOnAccepted(List<RoutedEvent> value) {
            return new TxDraft(kind,
                               key,
                               mutations,
                               guards,
                               pairs,
                               node,
                               attempt,
                               value,
                               eventOps,
                               window,
                               unit,
                               provenance);
        }

        /// The judgment operations this transaction carries that answer an event (see [JudgmentOp#eventOnly]): if the write is lost,
        /// failed or its judgment moved, they are decided again from here, since no sweep derives them.
        public TxDraft withEventOps(List<JudgmentOp> value) {
            return new TxDraft(kind,
                               key,
                               mutations,
                               guards,
                               pairs,
                               node,
                               attempt,
                               onAccepted,
                               value,
                               window,
                               unit,
                               provenance);
        }

        /// The retirement unit a CLEANUP draft was built with (#3828, design 3.4): resubmission asks the unit, never the flat lists.
        public TxDraft withUnit(RetirementUnit value) {
            return new TxDraft(kind,
                               key,
                               mutations,
                               guards,
                               pairs,
                               node,
                               attempt,
                               onAccepted,
                               eventOps,
                               window,
                               Option.some(value),
                               provenance);
        }

        /// The community state-change write this draft belongs to (`ActivationWindow#write`), so that its refusal or failure can tell its
        /// own window from another write's. 0 for a draft that is not a community state change.
        public TxDraft withWindow(long value) {
            return new TxDraft(kind,
                               key,
                               mutations,
                               guards,
                               pairs,
                               node,
                               attempt,
                               onAccepted,
                               eventOps,
                               value,
                               unit,
                               provenance);
        }

        public TxDraft nextAttempt() {
            return new TxDraft(kind,
                               key,
                               mutations,
                               guards,
                               pairs,
                               node,
                               attempt + 1,
                               onAccepted,
                               eventOps,
                               window,
                               unit,
                               provenance);
        }

        /// The same draft under `value`: [Provenance#WITNESS_STALE] when it is requeued unchanged after a stale-witness refusal,
        /// [Provenance#DERIVED] when the submission that carried it is recorded.
        public TxDraft withProvenance(Provenance value) {
            return new TxDraft(kind,
                               key,
                               mutations,
                               guards,
                               pairs,
                               node,
                               attempt,
                               onAccepted,
                               eventOps,
                               window,
                               unit,
                               value);
        }
    }

    /// A submission in flight, by correlation id: the leader value it carried, so that a refusal can tell a moved
    /// witness from a moved key.
    public record Submitted(String correlationId,
                            SubmitKind kind,
                            List<TxDraft> drafts,
                            long incarnation,
                            LeaderValue leader,
                            long atMono) {
        public Submitted {
            drafts = List.copyOf(drafts);
        }
    }

    /// Needed by tests that stamp rows: the process of a node as the model last admitted it.
    public Option<ProcessIncarnation> processOf(NodeId node) {
        return admissions.get(node)
                         .map(Admission::process);
    }
}
