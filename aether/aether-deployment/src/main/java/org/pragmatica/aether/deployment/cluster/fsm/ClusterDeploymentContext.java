// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster.fsm;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.config.CommunitySizing;
import org.pragmatica.aether.deployment.cluster.ClusterDeploymentManager;
import org.pragmatica.aether.deployment.cluster.CommunityPolicyView;
import org.pragmatica.aether.deployment.cluster.community.CommunityLivenessView;
import org.pragmatica.aether.deployment.cluster.DeploymentAtomicity;
import org.pragmatica.aether.deployment.cluster.fsm.write.FsmWriter;
import org.pragmatica.aether.deployment.membership.fsm.MemberDescriptor;
import org.pragmatica.aether.deployment.schema.SchemaOrchestratorService;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceTargetValue;
import org.pragmatica.cluster.node.ClusterNode;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.fsm.ClusterFsmEvent;
import org.pragmatica.consensus.rabia.CorrelationId;
import org.pragmatica.consensus.topology.TopologyManager;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.lang.Option;
import org.pragmatica.statemachine.Fsm;


public final class ClusterDeploymentContext {
    private final Fsm<ClusterDeploymentState, ClusterFsmEvent> fsm;
    private final NodeId self;
    private final FsmWriter writer;
    private final KVStore<AetherKey, AetherValue> kvStore;
    private final MessageRouter router;
    private final TopologyManager topologyManager;
    private final SchemaOrchestratorService schemaOrchestrator;
    private final Supplier<Set<NodeId>> coreCountedMembersSupplier;
    private final Supplier<Set<NodeId>> readyNodesSupplier;
    private final Supplier<Set<NodeId>> drainingNodesSupplier;
    private final Set<NodeId> seedNodes;
    private final DeploymentAtomicity atomicity;
    private final int coreMax;
    private final TimeSpan reconcileInterval;
    private final LongSupplier clock;
    /// Per-node membership `source` read-seam (worker-membership-spec §4.1 / D2): resolves the
    /// joining node's source label (from the membership FSM's [`MemberDescriptor#source`]) so the
    /// leader can mint/reuse a per-source community at role-assignment time. `none()` (or a blank
    /// source) means "unknown" and the caller falls back to the `"default"` source. Wired in
    /// `AetherNode` to `membershipFsmRef`; defaults to `node -> none()` in the legacy constructors
    /// so existing call sites (and tests) keep the community-less behaviour.
    private final Function<NodeId, Option<String>> memberSourceSupplier;
    /// Per-community sizing policy (worker-membership-spec §3.3 / §4.1): the `targetSize` stamped on a
    /// minted FORMING community and the `viabilityFloor` that gates its FORMING/DEGRADED → ACTIVE
    /// transition. Threaded from the node/deployment config so a small test/dev topology can run
    /// communities under the default size; legacy constructors default it to
    /// [CommunitySizing#DEFAULT] (target 100, floor 3) so existing call sites are unchanged.
    private final CommunitySizing communitySizing;
    /// The community policy the leader acts on (#241): the committed `[community_policy]`, the node-level
    /// [#communitySizing] when the committed config carries none.
    private final CommunityPolicyView communityPolicy;
    /// #590 core-absence read-seam. Late-wired rather than constructor-injected, matching the
    /// `setDrainTargets` / `setColdBootSupplier` idiom: the collector that backs it is built well after
    /// the deployment context, and every existing call site (production and test) keeps the
    /// pre-#590 behaviour until `AetherNode` supplies the real view.
    private volatile CommunityLivenessView communityLiveness = CommunityLivenessView.unwired();

    /// #731 round 3: the leader's own local SWIM-derived alive view, read by `sweepDeadRestoredWorkers`
    /// as a second, lower-latency signal alongside the committed `GovernorAnnouncementValue` roster —
    /// a fresh worker is present here the instant SWIM observes it, closing the up-to-one-reannounce-
    /// interval gap during which a live worker can be absent from every committed announcement.
    /// Late-wired (same idiom as `communityLiveness`).
    ///
    /// #731 round 4 (review re-check): unlike `CommunityLivenessView.unwired()` — whose `_ -> false`
    /// answer IS the safe answer for every input — an empty `Set::of()` local view is the WRONG safe
    /// default for this supplier: `sweepDeadRestoredWorkers`'s `!observed.contains && !local.contains`
    /// degenerates to the observed-only check the round-3 dual signal exists to strengthen, silently
    /// restoring the up-to-one-reannounce-interval lag bug on any leader where `AetherNode` has not
    /// yet run its wiring (deleting that one wiring call left every test green). `UNWIRED_MARKER` lets
    /// [#localAliveMembersWired] tell "never wired" from "wired but currently empty" by identity, so
    /// the sweep can fail SAFE (skip entirely; see [ClusterDeploymentState#sweepDeadRestoredWorkers])
    /// instead of silently falling back to the weaker check.
    private static final Supplier<Set<NodeId>> UNWIRED_MARKER = Set::of;

    private volatile Supplier<Set<NodeId>> localAliveMembersSupplier = UNWIRED_MARKER;
    /// #2937 (C17r legacy parity): local membership's current DEAD set, read at activation. Unwired it is empty, so activation
    /// synthesises no removal, as before.
    private volatile Supplier<Map<NodeId, MemberDescriptor>> deadMembersSupplier = Map::of;
    private final ClusterDeploymentState dormant;
    private final ClusterDeploymentState stopped;

    public ClusterDeploymentContext(Fsm<ClusterDeploymentState, ClusterFsmEvent> fsm,
                                    NodeId self,
                                    ClusterNode<KVCommand<AetherKey>> cluster,
                                    KVStore<AetherKey, AetherValue> kvStore,
                                    MessageRouter router,
                                    TopologyManager topologyManager,
                                    SchemaOrchestratorService schemaOrchestrator,
                                    Supplier<Set<NodeId>> coreCountedMembersSupplier,
                                    Supplier<Set<NodeId>> readyNodesSupplier,
                                    Supplier<Set<NodeId>> drainingNodesSupplier,
                                    Set<NodeId> seedNodes,
                                    DeploymentAtomicity atomicity,
                                    int coreMax,
                                    TimeSpan reconcileInterval) {
        this(fsm,
             self,
             cluster,
             kvStore,
             router,
             topologyManager,
             schemaOrchestrator,
             coreCountedMembersSupplier,
             readyNodesSupplier,
             drainingNodesSupplier,
             seedNodes,
             atomicity,
             coreMax,
             reconcileInterval,
             System::currentTimeMillis);
    }

    public ClusterDeploymentContext(Fsm<ClusterDeploymentState, ClusterFsmEvent> fsm,
                                    NodeId self,
                                    ClusterNode<KVCommand<AetherKey>> cluster,
                                    KVStore<AetherKey, AetherValue> kvStore,
                                    MessageRouter router,
                                    TopologyManager topologyManager,
                                    SchemaOrchestratorService schemaOrchestrator,
                                    Supplier<Set<NodeId>> coreCountedMembersSupplier,
                                    Supplier<Set<NodeId>> readyNodesSupplier,
                                    Supplier<Set<NodeId>> drainingNodesSupplier,
                                    Set<NodeId> seedNodes,
                                    DeploymentAtomicity atomicity,
                                    int coreMax,
                                    TimeSpan reconcileInterval,
                                    LongSupplier clock) {
        this(fsm,
             self,
             cluster,
             kvStore,
             router,
             topologyManager,
             schemaOrchestrator,
             coreCountedMembersSupplier,
             readyNodesSupplier,
             drainingNodesSupplier,
             seedNodes,
             atomicity,
             coreMax,
             reconcileInterval,
             clock,
             node -> Option.none());
    }

    public ClusterDeploymentContext(Fsm<ClusterDeploymentState, ClusterFsmEvent> fsm,
                                    NodeId self,
                                    ClusterNode<KVCommand<AetherKey>> cluster,
                                    KVStore<AetherKey, AetherValue> kvStore,
                                    MessageRouter router,
                                    TopologyManager topologyManager,
                                    SchemaOrchestratorService schemaOrchestrator,
                                    Supplier<Set<NodeId>> coreCountedMembersSupplier,
                                    Supplier<Set<NodeId>> readyNodesSupplier,
                                    Supplier<Set<NodeId>> drainingNodesSupplier,
                                    Set<NodeId> seedNodes,
                                    DeploymentAtomicity atomicity,
                                    int coreMax,
                                    TimeSpan reconcileInterval,
                                    LongSupplier clock,
                                    Function<NodeId, Option<String>> memberSourceSupplier) {
        this(fsm,
             self,
             cluster,
             kvStore,
             router,
             topologyManager,
             schemaOrchestrator,
             coreCountedMembersSupplier,
             readyNodesSupplier,
             drainingNodesSupplier,
             seedNodes,
             atomicity,
             coreMax,
             reconcileInterval,
             clock,
             memberSourceSupplier,
             CommunitySizing.DEFAULT);
    }

    public ClusterDeploymentContext(Fsm<ClusterDeploymentState, ClusterFsmEvent> fsm,
                                    NodeId self,
                                    ClusterNode<KVCommand<AetherKey>> cluster,
                                    KVStore<AetherKey, AetherValue> kvStore,
                                    MessageRouter router,
                                    TopologyManager topologyManager,
                                    SchemaOrchestratorService schemaOrchestrator,
                                    Supplier<Set<NodeId>> coreCountedMembersSupplier,
                                    Supplier<Set<NodeId>> readyNodesSupplier,
                                    Supplier<Set<NodeId>> drainingNodesSupplier,
                                    Set<NodeId> seedNodes,
                                    DeploymentAtomicity atomicity,
                                    int coreMax,
                                    TimeSpan reconcileInterval,
                                    LongSupplier clock,
                                    Function<NodeId, Option<String>> memberSourceSupplier,
                                    CommunitySizing communitySizing) {
        this.fsm = fsm;
        this.self = self;
        this.writer = FsmWriter.fsmWriter(cluster, kvStore, self);
        this.kvStore = kvStore;
        this.router = router;
        this.topologyManager = topologyManager;
        this.schemaOrchestrator = schemaOrchestrator;
        this.coreCountedMembersSupplier = coreCountedMembersSupplier;
        this.readyNodesSupplier = readyNodesSupplier;
        this.drainingNodesSupplier = drainingNodesSupplier;
        this.seedNodes = seedNodes;
        this.atomicity = atomicity;
        this.coreMax = coreMax;
        this.reconcileInterval = reconcileInterval;
        this.clock = clock;
        this.memberSourceSupplier = memberSourceSupplier;
        this.communitySizing = communitySizing;
        this.communityPolicy = CommunityPolicyView.communityPolicyView(kvStore, communitySizing);
        this.dormant = new ClusterDeploymentState.Dormant(this);
        this.stopped = new ClusterDeploymentState.Stopped(this);
    }

    /// #1109: where operator-attention conditions raised by the leader are reported. Log-only until the node binds its own sink (never a
    /// process-wide one: Ember runs several nodes in one JVM).
    private final AtomicReference<org.pragmatica.utility.warning.OperatorWarningSink> operatorWarnings = new AtomicReference<>(org.pragmatica.utility.warning.OperatorWarningSink.logOnly());

    /// #1109: slices the leader's gate has refused LOAD for, until their target commits. Kept here, not in `Active`, so the bound runs across leader
    /// FSM rebuilds on this node.
    private final ConcurrentMap<org.pragmatica.aether.artifact.Artifact, AwaitedTarget> awaitedTargets = new ConcurrentHashMap<>();

    /// #1109: the `SliceTargetValue` this leader last submitted per base and has not seen commit; what a re-submission puts again.
    private final ConcurrentMap<org.pragmatica.aether.artifact.ArtifactBase, org.pragmatica.aether.slice.kvstore.AetherValue.SliceTargetValue> pendingTargetPuts = new ConcurrentHashMap<>();

    private final AtomicReference<TimeSpan> awaitedTargetBound = new AtomicReference<>(org.pragmatica.aether.slice.SliceState.LOADING.timeout()
                                                                                                                                     .or(TimeSpan.timeSpan(2).minutes()));

    /// A slice whose LOAD the gate refused since `since`; `warned` once the warning was raised, `lastResubmitMs` when its target put was last re-submitted,
    /// `resubmission` the unowned re-submission that is not known to be applied yet (#4333).
    public record AwaitedTarget(long since,
                                boolean warned,
                                long lastResubmitMs,
                                Option<TargetResubmission> resubmission) {
        static AwaitedTarget awaitedTarget(long since,
                                           boolean warned,
                                           long lastResubmitMs,
                                           Option<TargetResubmission> resubmission) {
            return new AwaitedTarget(since, warned, lastResubmitMs, resubmission);
        }

        private AwaitedTarget resubmitting(TargetResubmission decision) {
            return resubmission.filter(decision::repeats)
                               .isPresent()
                   ? this
                   : awaitedTarget(since, warned, lastResubmitMs, Option.some(decision));
        }

        private AwaitedTarget applied(CorrelationId submissionId) {
            return awaitedTarget(since,
                                 warned,
                                 lastResubmitMs,
                                 resubmission.filter(current -> !current.submissionId()
                                                                        .equals(submissionId)));
        }
    }

    /// #4333: one decision to put the target of an unowned slice again, and the submission every attempt of it repeats. The decision
    /// is made from the mirror's `source` and from `lastPut`, the value the leader last submitted; while neither changes, the next
    /// attempt is the same submission. The value carries the clock, so commands built per attempt would be another submission.
    public record TargetResubmission(ClusterDeploymentManager.Blueprint source,
                                     Option<SliceTargetValue> lastPut,
                                     CorrelationId submissionId,
                                     List<KVCommand<AetherKey>> commands) {
        static TargetResubmission targetResubmission(ClusterDeploymentManager.Blueprint source,
                                                     Option<SliceTargetValue> lastPut,
                                                     List<KVCommand<AetherKey>> commands) {
            return new TargetResubmission(source, lastPut, CorrelationId.randomCorrelationId(), List.copyOf(commands));
        }

        private boolean repeats(TargetResubmission earlier) {
            return source.equals(earlier.source) && lastPut.equals(earlier.lastPut);
        }
    }

    /// #241: what the derived-community growth policy has decided but not yet seen commit, and the sources it has refused. Kept here, not in
    /// `Active`, so it survives a leader FSM rebuild on this node.
    private final CommunityAdmissionLedger communityAdmission = CommunityAdmissionLedger.communityAdmissionLedger();

    public CommunityAdmissionLedger communityAdmission() {
        return communityAdmission;
    }

    /// #3028 M2: the departure cleanup of each node whose chain has not finished. A worker that rejoins while its removal is in flight
    /// waits on it, so the removal's late directive delete cannot land after the join's directive check. Kept here, not in `Active`, so it
    /// survives a leader FSM rebuild on this node.
    private final ConcurrentMap<NodeId, Promise<Unit>> removalsInFlight = new ConcurrentHashMap<>();

    /// How long a worker join waits for its node's in-flight removal before it runs against the committed state: twice the consensus
    /// `applyTimeout` (30 s) [guess: 2 x]; a stuck commit or a leader change must not hold the join forever.
    private final AtomicReference<TimeSpan> removalWaitBound = new AtomicReference<>(TimeSpan.timeSpan(60).seconds());

    public ConcurrentMap<NodeId, Promise<Unit>> removalsInFlight() {
        return removalsInFlight;
    }

    public TimeSpan removalWaitBound() {
        return removalWaitBound.get();
    }

    @Contract
    public void setRemovalWaitBound(TimeSpan bound) {
        removalWaitBound.set(bound);
    }

    public org.pragmatica.utility.warning.OperatorWarningSink operatorWarnings() {
        return operatorWarnings.get();
    }

    @Contract
    public void setOperatorWarningSink(org.pragmatica.utility.warning.OperatorWarningSink sink) {
        operatorWarnings.set(sink);
    }

    public ConcurrentMap<org.pragmatica.aether.artifact.Artifact, AwaitedTarget> awaitedTargets() {
        return awaitedTargets;
    }

    public ConcurrentMap<org.pragmatica.aether.artifact.ArtifactBase, org.pragmatica.aether.slice.kvstore.AetherValue.SliceTargetValue> pendingTargetPuts() {
        return pendingTargetPuts;
    }

    /// The value the leader last submitted for the slice's base, when it names the slice's version.
    Option<SliceTargetValue> lastTargetPut(Artifact artifact) {
        return Option.option(pendingTargetPuts.get(artifact.base())).filter(put -> put.currentVersion()
                                                                                      .equals(artifact.version()));
    }

    /// The submission to issue for `decision` (#4333): the one in progress when it was made from the same state, else `decision`
    /// itself, which replaces it. None when the slice is no longer awaited.
    Option<TargetResubmission> resubmissionFor(Artifact artifact, TargetResubmission decision) {
        return Option.option(awaitedTargets.computeIfPresent(artifact, (_, entry) -> entry.resubmitting(decision))).flatMap(AwaitedTarget::resubmission);
    }

    /// The re-submission was applied (#4333). It is forgotten, so a target that is replaced afterwards is put by a new submission;
    /// repeating this one would be answered `AlreadyCommitted` and write nothing.
    @Contract
    void resubmissionApplied(Artifact artifact, CorrelationId submissionId) {
        awaitedTargets.computeIfPresent(artifact, (_, entry) -> entry.applied(submissionId));
    }

    /// How long the gate may refuse LOAD for a desired slice before the operator is told and the target put is re-submitted; the same default as
    /// the node-side parked-start bound (LOADING's 2 minutes).
    public TimeSpan awaitedTargetBound() {
        return awaitedTargetBound.get();
    }

    @Contract
    public void setAwaitedTargetBound(TimeSpan bound) {
        awaitedTargetBound.set(bound);
    }

    public long nowMs() {
        return clock.getAsLong();
    }

    public Fsm<ClusterDeploymentState, ClusterFsmEvent> fsm() {
        return fsm;
    }

    @Contract
    public void dispatch(ClusterFsmEvent event) {
        fsm.dispatch(event);
    }

    public ClusterDeploymentState dormant() {
        return dormant;
    }

    public ClusterDeploymentState stopped() {
        return stopped;
    }

    public ClusterDeploymentState.Active newActive() {
        var deactivated = new AtomicBoolean(false);

        return new ClusterDeploymentState.Active(this,
                                                 new ConcurrentHashMap<>(),
                                                 new ConcurrentHashMap<>(),
                                                 new ConcurrentHashMap<>(),
                                                 ConcurrentHashMap.newKeySet(),
                                                 new ConcurrentHashMap<>(),
                                                 new ConcurrentHashMap<>(),
                                                 ConcurrentHashMap.newKeySet(),
                                                 ConcurrentHashMap.newKeySet(),
                                                 ConcurrentHashMap.newKeySet(),
                                                 new ConcurrentHashMap<>(),
                                                 new ConcurrentHashMap<>(),
                                                 new ConcurrentHashMap<>(),
                                                 new ConcurrentHashMap<>(),
                                                 ConcurrentHashMap.newKeySet(),
                                                 new AtomicInteger(0),
                                                 deactivated,
                                                 writer.openTerm(deactivated::get));
    }

    public NodeId self() {
        return self;
    }

    public FsmWriter writer() {
        return writer;
    }

    public KVStore<AetherKey, AetherValue> kvStore() {
        return kvStore;
    }

    public MessageRouter router() {
        return router;
    }

    public TopologyManager topologyManager() {
        return topologyManager;
    }

    public SchemaOrchestratorService schemaOrchestrator() {
        return schemaOrchestrator;
    }

    public Supplier<Set<NodeId>> coreCountedMembersSupplier() {
        return coreCountedMembersSupplier;
    }

    public Supplier<Set<NodeId>> readyNodesSupplier() {
        return readyNodesSupplier;
    }

    /// Membership-v2: nodes currently reporting `NodeReportedState.DRAINING` via the metrics
    /// pong — the real, node-authoritative draining set. Replaces the synthetic
    /// `CoreMember.lifecycle() == DRAINING` projection. Wired in `AetherNode` to the pong
    /// readiness snapshot.
    public Supplier<Set<NodeId>> drainingNodesSupplier() {
        return drainingNodesSupplier;
    }

    /// The joining node's membership `source` label (worker-membership-spec §4.1 / D2), used by the
    /// leader to mint/reuse a per-source community at role-assignment time. `none()` when the source
    /// is unknown (untracked member or no descriptor yet); the caller defaults such a node to the
    /// `"default"` source. A blank source is surfaced as-is and normalized by the caller.
    public Option<String> memberSource(NodeId nodeId) {
        return memberSourceSupplier.apply(nodeId);
    }

    /// Per-community sizing policy (worker-membership-spec §3.3 / §4.1): the `targetSize` stamped on a
    /// minted FORMING community and the `viabilityFloor` gating its promotion to ACTIVE. Read by the
    /// `Active` state in place of the former hardcoded constants; defaults to
    /// [CommunitySizing#DEFAULT] (target 100, floor 3).
    public CommunitySizing communitySizing() {
        return communitySizing;
    }

    /// The community policy in force (#241): the committed `[community_policy]`, else [#communitySizing] with growth off.
    public CommunityPolicyView communityPolicy() {
        return communityPolicy;
    }

    /// The leader's observed community-liveness view (#590). Defaults to
    /// [CommunityLivenessView#unwired], which reports nothing absent.
    public CommunityLivenessView communityLiveness() {
        return communityLiveness;
    }

    /// Inject the observed community-liveness view. The pre-wiring default is
    /// [CommunityLivenessView#unwired]; pass that explicitly to restore it rather than clearing.
    @Contract
    public void setCommunityLiveness(CommunityLivenessView view) {
        communityLiveness = view;
    }

    /// The leader's local SWIM-derived alive-member view (#731 round 3). Defaults to
    /// [#UNWIRED_MARKER] (an empty `Set::of`) until wired — since #731 round 4, that default is never
    /// actually consulted by the sweep: [#localAliveMembersWired] gates `sweepDeadRestoredWorkers` to
    /// skip entirely while unwired, rather than degenerating to the round-2-era observed-only check
    /// this empty set would otherwise silently reproduce.
    public Supplier<Set<NodeId>> localAliveMembersSupplier() {
        return localAliveMembersSupplier;
    }

    /// #731 round 4: true once [#setLocalAliveMembersSupplier] has been called at least once — false
    /// means `AetherNode` (or a test) has not wired the real `MembershipFsm`-backed view yet, and
    /// `sweepDeadRestoredWorkers` must fail SAFE (remove nothing) rather than treat the still-default
    /// empty set as "confirmed absent everywhere locally".
    public boolean localAliveMembersWired() {
        return localAliveMembersSupplier != UNWIRED_MARKER;
    }

    /// Inject the local alive-member supplier. There is no supported way to revert to "unwired" once
    /// this has been called — the #731 round-4 safe default only protects the window before
    /// `AetherNode` wires the real view; a caller past that point owns keeping the supplier live.
    @Contract
    public void setLocalAliveMembersSupplier(Supplier<Set<NodeId>> supplier) {
        localAliveMembersSupplier = supplier;
    }

    /// #2937: local membership's current DEAD set (`MembershipFsm.deadMembers()`), read once per activation.
    public Supplier<Map<NodeId, MemberDescriptor>> deadMembersSupplier() {
        return deadMembersSupplier;
    }

    /// Inject the DEAD-set supplier (#2937).
    @Contract
    public void setDeadMembersSupplier(Supplier<Map<NodeId, MemberDescriptor>> supplier) {
        deadMembersSupplier = supplier;
    }

    public Set<NodeId> seedNodes() {
        return seedNodes;
    }

    public DeploymentAtomicity atomicity() {
        return atomicity;
    }

    public int coreMax() {
        return coreMax;
    }

    public TimeSpan reconcileInterval() {
        return reconcileInterval;
    }

    public boolean isActive() {
        return fsm.current() instanceof ClusterDeploymentState.Active;
    }
}
