// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster.fsm2;

import java.util.Map;
import java.util.Set;

import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.rabia.VoterConfiguration;
import org.pragmatica.lang.Option;


/// The read seams of the cluster FSM (spec CI-15, CI-15c): an immutable snapshot of what membership and the local
/// wiring say, delivered with the input that needs it (R-3.1.1) and never read from inside the transition function.
///
/// - `countedCores`, `draining`: the placement audience (B-034, B-035).
/// - `ready`: the third audience input (B-034, B-035), `none` while the readiness view has not observed anything (#3870): an unwired view is
///   not an empty one, so every reader waits on `none` and only a wired empty view is an empty audience. The `none` is produced where the
///   view is built (`AetherNode.readyView`), never by a consumer.
/// - `coreView`: membership's current **core** member set (`MembershipFsm.coreMembers()`), `none` while the seam is unwired (R-2.15; C10). It
///   also feeds the core liveness evidence (R-2.11 (b)) and the deferral of C17b for a liveness-pending core (G-4); `none` makes both no-ops.
/// - `localAlive`: the leader's local alive view, `none` while the supplier is unwired (R-2.15, M8-2).
/// - `superseded`: ids whose retirement tombstone carries `supersededBy` (J1).
/// - `memberSource`: the membership `source` label per node, for the worker community choice (B-070).
/// - `coreRoleMembers`: every member tracked with `role=core`, voter or not (#2887): a surplus core is never a voter, a swapped-out core stops being
///   one and a joining core is not yet one. `Absence.classOf` unions it with the boot-time `Settings.seedCores`, so a core absent from the boot
///   topology snapshot (cloud discovery) is classed CORE once the cluster admits it, and stays CORE after it departs (DEAD members stay tracked).
/// - `rabiaVoters`: the voter configuration the consensus layer has installed (`RabiaNode.voterConfiguration()`), `none` while genesis is
///   pending or the seam is unwired. Membership genesis reads its roster here and only here (C-W1-GENESIS, #4268: the epoch-0 roster, never
///   one membership computes).
public record Seams(Set<NodeId> countedCores,
                    Option<Set<NodeId>> ready,
                    Set<NodeId> draining,
                    Option<Set<NodeId>> coreView,
                    Option<Set<NodeId>> localAlive,
                    Set<NodeId> superseded,
                    Map<NodeId, String> memberSource,
                    Set<NodeId> coreRoleMembers,
                    Option<VoterConfiguration> rabiaVoters) {
    public static final Seams UNWIRED = new Seams(Set.of(),
                                                  Option.none(),
                                                  Set.of(),
                                                  Option.none(),
                                                  Option.none(),
                                                  Set.of(),
                                                  Map.of(),
                                                  Set.of(),
                                                  Option.none());

    public Seams {
        countedCores = Set.copyOf(countedCores);
        ready = ready.map(Set::copyOf);
        draining = Set.copyOf(draining);
        coreView = coreView.map(Set::copyOf);
        localAlive = localAlive.map(Set::copyOf);
        superseded = Set.copyOf(superseded);
        memberSource = Map.copyOf(memberSource);
        coreRoleMembers = Set.copyOf(coreRoleMembers);
    }

    public static Seams seams(Set<NodeId> countedCores,
                              Option<Set<NodeId>> ready,
                              Set<NodeId> draining,
                              Option<Set<NodeId>> coreView,
                              Option<Set<NodeId>> localAlive,
                              Set<NodeId> superseded,
                              Map<NodeId, String> memberSource,
                              Set<NodeId> coreRoleMembers) {
        return new Seams(countedCores,
                         ready,
                         draining,
                         coreView,
                         localAlive,
                         superseded,
                         memberSource,
                         coreRoleMembers,
                         Option.none());
    }

    public Seams withCountedCores(Set<NodeId> value) {
        return new Seams(value,
                         ready,
                         draining,
                         coreView,
                         localAlive,
                         superseded,
                         memberSource,
                         coreRoleMembers,
                         rabiaVoters);
    }

    /// A readiness view that exists and holds `value`.
    public Seams withReady(Set<NodeId> value) {
        return withReady(Option.some(value));
    }

    public Seams withReady(Option<Set<NodeId>> value) {
        return new Seams(countedCores,
                         value,
                         draining,
                         coreView,
                         localAlive,
                         superseded,
                         memberSource,
                         coreRoleMembers,
                         rabiaVoters);
    }

    public Seams withDraining(Set<NodeId> value) {
        return new Seams(countedCores,
                         ready,
                         value,
                         coreView,
                         localAlive,
                         superseded,
                         memberSource,
                         coreRoleMembers,
                         rabiaVoters);
    }

    public Seams withCoreView(Option<Set<NodeId>> value) {
        return new Seams(countedCores,
                         ready,
                         draining,
                         value,
                         localAlive,
                         superseded,
                         memberSource,
                         coreRoleMembers,
                         rabiaVoters);
    }

    public Seams withLocalAlive(Option<Set<NodeId>> value) {
        return new Seams(countedCores,
                         ready,
                         draining,
                         coreView,
                         value,
                         superseded,
                         memberSource,
                         coreRoleMembers,
                         rabiaVoters);
    }

    public Seams withSuperseded(Set<NodeId> value) {
        return new Seams(countedCores,
                         ready,
                         draining,
                         coreView,
                         localAlive,
                         value,
                         memberSource,
                         coreRoleMembers,
                         rabiaVoters);
    }

    public Seams withMemberSource(Map<NodeId, String> value) {
        return new Seams(countedCores,
                         ready,
                         draining,
                         coreView,
                         localAlive,
                         superseded,
                         value,
                         coreRoleMembers,
                         rabiaVoters);
    }

    public Seams withCoreRoleMembers(Set<NodeId> value) {
        return new Seams(countedCores,
                         ready,
                         draining,
                         coreView,
                         localAlive,
                         superseded,
                         memberSource,
                         value,
                         rabiaVoters);
    }

    public Seams withRabiaVoters(Option<VoterConfiguration> value) {
        return new Seams(countedCores,
                         ready,
                         draining,
                         coreView,
                         localAlive,
                         superseded,
                         memberSource,
                         coreRoleMembers,
                         value);
    }
}
