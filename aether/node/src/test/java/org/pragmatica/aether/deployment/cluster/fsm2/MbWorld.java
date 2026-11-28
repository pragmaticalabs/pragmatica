// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster.fsm2;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.Set;
import java.util.function.UnaryOperator;

import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.config.cluster.CommunityPlacement;
import org.pragmatica.aether.deployment.cluster.DeploymentAtomicity;
import org.pragmatica.aether.slice.generation.Epoch;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.ActivationDirectiveKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.ClusterConfigKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.CommunityKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.GovernorAnnouncementKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.NodeDepartureKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.NodeRoutesKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceDesiredKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceObservedKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceTargetKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ActivationDirectiveValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ClusterConfigValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DepartureCause;
import org.pragmatica.aether.slice.kvstore.AetherValue.DepartureState;
import org.pragmatica.aether.slice.kvstore.AetherValue.Generation;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeDepartureValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeRoutesValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceGoal;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceObservedState;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceTargetValue;
import org.pragmatica.aether.slice.kvstore.CommunityState;
import org.pragmatica.aether.worker.governor.GovernorAnnouncer;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.BootTokens;
import org.pragmatica.lang.Option;

import static org.pragmatica.aether.deployment.cluster.fsm2.Fixtures.*;


/// A membership world for the tests of the membership half: the harness, the leader, the cores, and a **real**
/// `BootTokens` registry that gives a node its boot token (`0` while the registry has recorded none, which is the unknown
/// path of C8). Admissions handed to the FSM are built from the registry, never stubbed.
final class MbWorld {
    final FsmHarness h;
    private long configVersion;
    final BootTokens tokens = BootTokens.bootTokens(0x7001L);
    final Set<NodeId> cores = new HashSet<>();

    MbWorld(Settings settings) {
        this.h = new FsmHarness(settings);
        h.commitLeader(FsmHarness.SELF, 1L);
    }

    static MbWorld world(NodeId... cores) {
        var w = new MbWorld(Settings.settings(FsmHarness.SELF, DeploymentAtomicity.ALL_OR_NOTHING, Set.of(), bounds()));

        for (var core : cores) {
            w.cores.add(core);
        }

        w.syncCores();

        return w;
    }

    static MbWorld worldWithSeeds(Set<NodeId> seeds, NodeId... cores) {
        var w = new MbWorld(Settings.settings(FsmHarness.SELF, DeploymentAtomicity.ALL_OR_NOTHING, seeds, bounds()));

        for (var core : cores) {
            w.cores.add(core);
        }

        w.syncCores();

        return w;
    }

    /// A world whose configured core nodes are `seedCores` (`Settings.seedCores`, #2868); `seedNodes` stays empty, as in production.
    static MbWorld worldWithSeedCores(Set<NodeId> seedCores, NodeId... cores) {
        var w = new MbWorld(Settings.settings(FsmHarness.SELF, DeploymentAtomicity.ALL_OR_NOTHING, Set.of(), bounds())
                                    .withSeedCores(seedCores));

        for (var core : cores) {
            w.cores.add(core);
        }

        w.syncCores();

        return w;
    }

    /// A world whose communities are viable with `floor` live members (the default floor is 3).
    static MbWorld worldWithFloor(int floor, NodeId... cores) {
        var w = new MbWorld(Settings.settings(FsmHarness.SELF,
                                              DeploymentAtomicity.ALL_OR_NOTHING,
                                              Set.of(),
                                              bounds())
                                    .withCommunitySizing(100, floor));

        for (var core : cores) {
            w.cores.add(core);
        }

        w.syncCores();

        return w;
    }

    private void syncCores() {
        h.seams = h.seams.withCountedCores(cores).withReady(cores);
    }

    // -- the registry ----------------------------------------------------------------------------------------------
    /// Membership admits `node` at `epoch`: the registry records `token` (nothing when 0, the unknown path), and the
    /// admission is built from what the registry says.
    Admission admit(NodeId node, long token) {
        tokens.admit(node, token);
        var admission = admissionOf(node);

        h.admissions.put(node, admission);

        return admission;
    }

    /// The admission as the registry sees the node now.
    Admission admissionOf(NodeId node) {
        return new Admission(process(tokens.tokenOf(node)));
    }

    // -- fixtures written before activation ------------------------------------------------------------------------
    MbWorld target(Artifact artifact, int instances, String placement) {
        var target = new SliceTargetValue(artifact.version(),
                                          instances,
                                          1,
                                          Option.none(),
                                          placement,
                                          FsmHarness.START_WALL,
                                          Option.none(),
                                          Option.none(),
                                          Option.none());

        h.seedQuietly(new SliceTargetKey(artifact.base()), target);

        return this;
    }

    MbWorld directive(NodeId node, ActivationDirectiveValue directive) {
        h.seedQuietly(new ActivationDirectiveKey(node), directive);

        return this;
    }

    MbWorld community(String id, int targetSize, CommunityState state) {
        h.seedQuietly(new CommunityKey(id), Fixtures.community("default", targetSize, state));

        return this;
    }

    /// An instance the way a healthy node leaves it: the goal at `gen`, and the node's row for that generation.
    MbWorld instance(NodeId node,
                     Artifact artifact,
                     SliceGoal goal,
                     SliceObservedState state,
                     Generation gen,
                     long token) {
        h.seedQuietly(new SliceDesiredKey(node, artifact), desired(goal, gen));
        h.seedQuietly(new SliceObservedKey(node, artifact), row(state, 1L, gen, process(token)));

        return this;
    }

    MbWorld routes(NodeId node, Artifact artifact) {
        h.seedQuietly(new NodeRoutesKey(node, artifact), new NodeRoutesValue(List.of(), Epoch.ZERO));

        return this;
    }

    MbWorld record(NodeId node, DepartureState state, long epoch, long token, DepartureCause cause) {
        h.seedQuietly(new NodeDepartureKey(node),
                      new NodeDepartureValue(state,
                                             epoch,
                                             process(token),
                                             cause == null
                                             ? Option.none()
                                             : Option.some(cause),
                                             FsmHarness.START_WALL));

        return this;
    }

    /// NT-88 J9 hook: the join of `node` matches no row of the table (under MQ-4 no enumerated combination reaches J9).
    MbWorld unforeseen(NodeId node) {
        var model = h.model();

        model.unforeseenJoins = model.unforeseenJoins.add(node);

        return this;
    }

    MbWorld seams(UnaryOperator<Seams> change) {
        h.seams = change.apply(h.seams);

        return this;
    }

    /// B-070: commit a cluster config whose `[community.<id>]` sections are `policies`, the way an operator's apply does; the indexer
    /// reads the worker community policies from that committed row (`ClusterModel.communityPlacements`). Before activation the row
    /// already exists (seeded quietly, read by the rebuild); while active it is a committed write the FSM is notified of.
    MbWorld placements(Map<String, CommunityPlacement> policies) {
        configVersion++;
        var value = new ClusterConfigValue(Option.some(placementToml(policies)), "test", "1.0.0", List.of(), 3, 3, "forge", configVersion, 0L);

        if (h.isActive()) {
            h.seed(ClusterConfigKey.CURRENT, value);
        } else {
            h.seedQuietly(ClusterConfigKey.CURRENT, value);
        }

        return this;
    }

    private static String placementToml(Map<String, CommunityPlacement> policies) {
        var zones = new TreeMap<String, TreeSet<String>>();

        policies.values()
                .forEach(policy -> policy.locations()
                                         .forEach(location -> zones.computeIfAbsent(location.source(), _ -> new TreeSet<>())
                                                                   .addAll(location.zone()
                                                                                   .stream()
                                                                                   .toList())));
        var toml = new StringBuilder("config_version = \"1.0.0\"\n[cluster]\nname = \"test\"\nversion = \"1.0.0\"\n"
                                     + "[source.fixture-cores]\ntype = \"forge\"\n[source.fixture-cores.core]\ncount = 3\n");

        zones.forEach((source, sourceZones) -> toml.append(sourceSection(source, sourceZones)));
        new TreeMap<>(policies).forEach((id, policy) -> toml.append(communitySection(id, policy)));

        return toml.toString();
    }

    private static String sourceSection(String source, TreeSet<String> zones) {
        var zoneLine = zones.isEmpty()
                       ? ""
                       : "zones = [" + String.join(", ", zones.stream().map(zone -> "\"" + zone + "\"").toList()) + "]\n";

        return "[source." + source + "]\ntype = \"forge\"\n" + zoneLine + "[source." + source + ".worker]\ncount = 0\n";
    }

    private static String communitySection(String id, CommunityPlacement policy) {
        var toml = new StringBuilder("[community." + id + "]\ntarget_size = " + policy.targetSize() + "\n");
        var index = 0;

        for (var location : policy.locations()) {
            toml.append("[community." + id + ".placement.l" + index++ + "]\nsource = \"" + location.source() + "\"\n"
                        + location.zone().map(zone -> "zone = \"" + zone + "\"\n").or("")
                        + "minimum = " + location.minimum() + "\nweight = " + location.weight() + "\n");
        }

        return toml.toString();
    }

    // -- while active ----------------------------------------------------------------------------------------------
    MbWorld refreshSeams(UnaryOperator<Seams> change) {
        h.seams = change.apply(h.seams);
        h.deliver(new ClusterInput.SeamsRefreshed(h.seams));

        return this;
    }

    MbWorld activate() {
        h.activate();

        return this;
    }

    /// Activate, then deliver a sample identical to the `Rebuild` snapshot. This is a HARNESS order, not a production one (#3870 r2 F2): `SeamPoller.start`
    /// runs at node start, not after a `Rebuild`, and `SeamPoller.deliverIfChanged` delivers only a sample that differs from the last delivered one, so
    /// production delivers this sample only when the seams changed between the poller's last delivery and the `Rebuild`. Tests that use it skip the
    /// no-sample path; that path is `UnwiredReadinessTest`. #3870 r2 lane B: once `sampledAfterRebuild` no longer gates the audience event, replace
    /// every use with `activate()` (the invariant needs no sample); keep it only where a test needs a sample to arrive.
    MbWorld activateSampled() {
        h.activate();
        h.deliver(new ClusterInput.SeamsRefreshed(h.seams));

        return this;
    }

    /// Activate with a DEPARTED worker record still carrying its directive: since #3193 C17b retires that directive, so the state
    /// exists only until C17b commits. Only the CLEANUP submission is lost here, which models the join arriving first.
    MbWorld activateBeforeC17b() {
        h.loseKinds = java.util.Set.of(ClusterModel.SubmitKind.CLEANUP);
        h.activate();
        h.loseKinds = java.util.Set.of();

        return this;
    }

    /// For a test that observes a DEPARTED worker's record and directive standing together: since #3193 that state lasts only until C17b
    /// commits, so the CLEANUP submission (still logged) is lost for the whole test.
    MbWorld c17bLost() {
        h.loseKinds = java.util.Set.of(ClusterModel.SubmitKind.CLEANUP);

        return this;
    }

    /// A committed governor announcement (a LeaderTransaction through the real applier).
    MbWorld announce(String community, NodeId governor, NodeId... members) {
        h.seed(new GovernorAnnouncementKey(community), roster(governor, false, members));
        h.drain();

        return this;
    }

    MbWorld announceDissolved(String community, NodeId governor, NodeId... members) {
        h.seed(new GovernorAnnouncementKey(community), roster(governor, true, members));
        h.drain();

        return this;
    }

    long reannounceMs() {
        return GovernorAnnouncer.DEFAULT_REANNOUNCE_INTERVAL.millis();
    }

    /// The governor re-announces `members` at the real fixed rate for `seconds`, with the local alive view following `alive`.
    MbWorld reannounceFor(String community, NodeId governor, long seconds, Set<NodeId> alive, NodeId... members) {
        var rounds = Math.max(1, seconds * 1000L / reannounceMs());

        for (var i = 0L; i < rounds; i++) {
            announce(community, governor, members);
            refreshSeams(s -> s.withLocalAlive(Option.some(alive)));
            h.advance(reannounceMs());
        }

        return this;
    }

    Option<AetherValue> stored(AetherKey key) {
        return h.store.get(key);
    }

    boolean present(AetherKey key) {
        return stored(key).isPresent();
    }

    Option<NodeDepartureValue> recordOf(NodeId node) {
        return stored(new NodeDepartureKey(node)).filter(NodeDepartureValue.class::isInstance)
                     .map(NodeDepartureValue.class::cast);
    }

    boolean counts(NodeId node) {
        return Rows.counts(h.model(), node);
    }

    static SlicePair pair(NodeId node, Artifact artifact) {
        return SlicePair.slicePair(node, artifact);
    }

    // -- worker communities and time (membership half) -------------------------------------------------------------
    static final String C = "default-w-0";
    static final NodeId GOV = node("governor-1");

    /// The worker token of a fixture worker, stable per name.
    static long tokenOf(NodeId node) {
        return 0x1000L + Math.abs(node.id().hashCode() % 0xFFFF);
    }

    /// A community of workers: each has its directive, a registry token and an admission; the seams wire the core view
    /// (cores only, N6-1), the local alive view (`alive`) and mark every worker ready.
    MbWorld workers(String community, int targetSize, Set<NodeId> alive, NodeId... members) {
        for (var member : members) {
            admit(member, tokenOf(member));
        }

        return workersUnadmitted(community, targetSize, alive, members);
    }

    /// The same, without telling the registry or membership anything about the workers (the leader that knows no token).
    MbWorld workersUnadmitted(String community, int targetSize, Set<NodeId> alive, NodeId... members) {
        community(community, targetSize, CommunityState.ACTIVE);
        for (var member : members) {
            directive(member, Fixtures.worker(community));
        }

        var ready = new HashSet<NodeId>(cores);

        ready.addAll(List.of(members));

        return seams(s -> s.withCoreView(Option.some(Set.copyOf(cores)))
                           .withReady(ready)
                           .withLocalAlive(Option.some(Set.copyOf(alive))));
    }

    /// The governor re-announces `listed` at the real rate for `durationMs`, the local alive view following `alive`; every
    /// round announces first and then lets the real rate elapse, so the last event of the run is a full interval old at most.
    MbWorld evolve(String community, NodeId governor, Set<NodeId> alive, List<NodeId> listed, long durationMs) {
        var elapsed = 0L;

        while (elapsed < durationMs) {
            announce(community, governor, listed.toArray(new NodeId[0]));
            refreshSeams(s -> s.withLocalAlive(Option.some(alive)));
            var step = Math.min(reannounceMs(), durationMs - elapsed);

            h.advance(step);
            elapsed += step;
        }

        return this;
    }

    /// Advance (with the announcements flowing) until the leader-local monotonic clock reads `targetNs`, then reconcile once.
    MbWorld evolveUntil(long targetNs, String community, NodeId governor, Set<NodeId> alive, List<NodeId> listed) {
        evolve(community, governor, alive, listed, Math.max(0L, (targetNs - h.monoNs) / 1_000_000L));
        h.deliver(new ClusterInput.Reconcile());

        return this;
    }

    List<ClusterEffect.Submit> inferred() {
        return h.submits(ClusterModel.SubmitKind.INFERRED_DEPARTURE);
    }

    Option<Long> since(NodeId node) {
        return h.model()
                .absentSince(node);
    }
}
