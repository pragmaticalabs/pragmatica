// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster.fsm2;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.config.TimeoutsConfig.ClusterTimeouts;
import org.pragmatica.aether.config.WorkerConfig.SwimSettings;
import org.pragmatica.aether.deployment.membership.MembershipConfig;
import org.pragmatica.aether.node.deployment.Fsm2TestSupport;
import org.pragmatica.aether.node.deployment.SeamPoller;
import org.pragmatica.aether.slice.blueprint.BlueprintId;
import org.pragmatica.aether.slice.blueprint.ExpandedBlueprint;
import org.pragmatica.aether.slice.blueprint.ResolvedSlice;
import org.pragmatica.aether.slice.generation.Epoch;
import org.pragmatica.aether.slice.kvstore.AetherValue.ActivationDirectiveValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.AppBlueprintValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.CommunityValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DurableResource;
import org.pragmatica.aether.slice.kvstore.AetherValue.Generation;
import org.pragmatica.aether.slice.kvstore.AetherValue.GovernorAnnouncementValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ProcessIncarnation;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceDesiredValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceGoal;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceObservedState;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceObservedValue;
import org.pragmatica.aether.slice.kvstore.CommunityState;
import org.pragmatica.aether.worker.governor.GovernorAnnouncer;
import org.pragmatica.aether.slice.kvstore.AetherValue.FsmWarningValue;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.hlc.HlcTimestamp;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.Option;
import org.pragmatica.swim.SwimConfig;


/// Fixtures for the cluster FSM tests: identities, artifacts, rows, blueprints, and the absence bounds derived from the
/// **real** defaults (spec 8.3: a change to any default moves the test's boundary with it).
final class Fixtures {
    private Fixtures() {}

    static final NodeId CORE_1 = node("core-1");
    static final NodeId CORE_2 = node("core-2");
    static final NodeId CORE_3 = node("core-3");
    static final Artifact ORDERS = artifact("org.example:orders:1.0.0");
    static final Artifact ORDERS_V2 = artifact("org.example:orders:2.0.0");
    static final Artifact BILLING = artifact("org.example:billing:1.0.0");
    /// The owner of a slice target in a test that is not about ownership.
    static final BlueprintId TARGET_OWNER = blueprintId("org.example:owner:1.0.0");

    static NodeId node(String id) {
        return NodeId.nodeId(id).unwrap();
    }

    static Artifact artifact(String coordinates) {
        return Artifact.artifact(coordinates).unwrap();
    }

    static BlueprintId blueprintId(String coordinates) {
        return BlueprintId.blueprintId(artifact(coordinates));
    }

    /// The core set the fixture bounds cover: the fixture worlds hold three cores (`CORE_1`..`CORE_3`).
    static final int FIXTURE_MAX_CORES = 3;

    /// B_rm, B_w and S_ann from the real configuration defaults (R-2.14, R-2.14b, R-2.14c).
    static AbsenceBounds bounds() {
        var swim = SwimConfig.DEFAULT;

        return AbsenceBounds.derive(swim.suspectTimeout(),
                                    SwimSettings.swimSettings().suspectTimeout(),
                                    swim.lhmMaxScore(),
                                    SwimConfig.MAX_CLUSTER_SIZE_WINDOW_MULTIPLIER,
                                    GovernorAnnouncer.DEFAULT_REANNOUNCE_INTERVAL,
                                    ClusterTimeouts.clusterTimeouts().communityAbsence(),
                                    Fsm2TestSupport.suspicionLag(swim,
                                                                 FIXTURE_MAX_CORES,
                                                                 MembershipConfig.membershipConfig().splitTimeout()))
                            .unwrap();
    }

    /// A cluster large enough that SWIM's window multiplier is at its cap.
    static final int LARGE_CLUSTER = 100;

    /// The worst case a dead core stays listed in the leader's core view (MEMBER + SUSPECT), modelled from SWIM's and the membership's own
    /// constants rather than from `suspicionLag` (cluster assessment delta 4): it is first probed up to `cores - 1` periods after it died
    /// (least-recently-probed rotation), the direct and indirect probes time out, SWIM arms `suspectTimeout x lhmMaxScore x min(max(1,
    /// ln(N + 1)), 3)` (`SwimProtocol`'s window, at its cap from about 20 members), the expiry is seen on the next period tick, the
    /// membership's backstop keeps the SUSPECT core counted for `splitTimeout`, and the core view is sampled every `SeamPoller.INTERVAL_MS`.
    static long worstCaseListedNanos(int cores) {
        var swim = SwimConfig.DEFAULT;
        var period = swim.period().nanos();
        var window = Math.min(Math.max(1d, Math.log(LARGE_CLUSTER + 1)),
                              3d);

        return (cores - 1) * period + 2 * swim.probeTimeout()
                                              .nanos() + (long)(swim.suspectTimeout()
                                                                    .nanos() * swim.lhmMaxScore() * window) + period + MembershipConfig.membershipConfig()
                                                                                                                                       .splitTimeout()
                                                                                                                                       .nanos() + TimeSpan.timeSpan(SeamPoller.INTERVAL_MS)
                                                                                                                                                          .millis()
                                                                                                                                                          .nanos();
    }

    static long ms(long nanos) {
        return nanos / 1_000_000L;
    }

    static ProcessIncarnation process(long token) {
        return new ProcessIncarnation(1_760_000_000_000L + token, token);
    }

    /// #3274: a committed warning row written by another node (not this leader's stamp), as a snapshot or a late put delivers it.
    static FsmWarningValue otherNodesRow(java.util.Map<String, String> members, boolean open, String message) {
        return otherNodesRow(members, open, message, 1L);
    }

    /// #3203: [#otherNodesRow] at a given per-key revision. A later committed write of a key carries a higher revision than the row it
    /// replaced (the writer raises it by one, and the CAS on the whole row admits one writer per revision), so a fixture that commits a
    /// second row of a key gives it the next one: the mirror takes a row only above the revision it holds (Warnings.indexRow).
    static FsmWarningValue otherNodesRow(java.util.Map<String, String> members,
                                         boolean open,
                                         String message,
                                         long revision) {
        return FsmWarningValue.fsmWarningValue(members, open, message, revision, CORE_2, process(1L), 1L);
    }

    static Admission admission(long token) {
        return new Admission(process(token));
    }

    static Generation gen(long counter) {
        return new Generation(1L, counter);
    }

    static SliceDesiredValue desired(SliceGoal goal, Generation generation) {
        return new SliceDesiredValue(goal, generation, FsmHarness.START_WALL);
    }

    static SliceObservedValue row(SliceObservedState state,
                                  long version,
                                  Generation generation,
                                  ProcessIncarnation process) {
        return new SliceObservedValue(state,
                                      version,
                                      generation,
                                      process,
                                      Option.none(),
                                      false,
                                      1,
                                      List.of("handle"),
                                      FsmHarness.START_WALL);
    }

    static SliceObservedValue failedRow(long version,
                                        Generation generation,
                                        ProcessIncarnation process,
                                        boolean fatal) {
        return new SliceObservedValue(SliceObservedState.FAILED,
                                      version,
                                      generation,
                                      process,
                                      Option.some("boom"),
                                      fatal,
                                      1,
                                      List.of(),
                                      FsmHarness.START_WALL);
    }

    static ResolvedSlice slice(Artifact artifact, int instances, int minAvailable, Set<Artifact> dependencies) {
        return new ResolvedSlice(artifact,
                                 instances,
                                 minAvailable,
                                 false,
                                 dependencies,
                                 Option.none(),
                                 Option.none(),
                                 Option.none());
    }

    /// The record of a publish whose slices use no durable resource.
    static AppBlueprintValue blueprint(String id, boolean registerOnly, String attempt, ResolvedSlice... slices) {
        var expanded = ExpandedBlueprint.expandedBlueprint(blueprintId(id), List.of(slices));
        var unused = List.of(slices)
                         .stream()
                         .collect(Collectors.toMap(ResolvedSlice::artifact,
                                                   _ -> List.<DurableResource> of(),
                                                   (first, _) -> first));

        return AppBlueprintValue.appBlueprintValue(expanded, registerOnly, attempt, Map.of(), unused, 1L);
    }

    static ActivationDirectiveValue worker(String community) {
        return ActivationDirectiveValue.worker(community, "");
    }

    static CommunityValue community(String source, int targetSize, CommunityState state) {
        return new CommunityValue(source,
                                  ActivationDirectiveValue.WORKER,
                                  targetSize,
                                  state,
                                  FsmHarness.START_WALL,
                                  Option.none());
    }

    /// A governor announcement (a roster) of community members, at a fixed epoch so that re-announcing is a refresh.
    static GovernorAnnouncementValue roster(NodeId governor, boolean dissolved, NodeId... members) {
        return new GovernorAnnouncementValue(governor,
                                             members.length,
                                             List.of(members),
                                             "10.0.0.1:9000",
                                             FsmHarness.START_WALL,
                                             1L,
                                             Epoch.ZERO,
                                             Epoch.ZERO,
                                             HlcTimestamp.ZERO,
                                             dissolved);
    }
}
