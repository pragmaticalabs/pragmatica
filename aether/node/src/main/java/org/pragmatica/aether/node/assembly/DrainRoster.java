// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.assembly;

import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

import org.pragmatica.aether.deployment.cluster.SliceOwnershipQuery;
import org.pragmatica.aether.deployment.membership.fsm.MemberDescriptor;
import org.pragmatica.aether.deployment.membership.fsm.MembershipFsm;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.ActivationDirectiveKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ActivationDirectiveValue;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.Budget;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.Floor;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.TargetRole;
import org.pragmatica.aether.slice.kvstore.SliceRowSource;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.io.TimeSpan;


/// The leader's reads an ACCEPT carries (#3413 P11a B5, G30): the disruption budget's inputs (the installed voters and the cores the
/// membership state machine counts), the target's role and the slice floor's inputs. Every read is taken on every call, so a re-run of a
/// lost race judges the current electorate and the current slice rows.
///
/// The role rule is the route's former one, moved to where the writer's input is built (F4): a voter is a CORE; otherwise the committed
/// activation role, then the membership descriptor's role, names a WORKER when it is `worker` or `spot`; anything else is a CORE.
///
/// The floor counts every member the state machine counts (workers carry slices), and is [Floor#none()] for a target that is not one of
/// them: draining a node that is no longer capacity changes no availability, so the request is not blamed for a breach it did not cause
/// (#1720). Before the state machine or the slice rows exist (the boot window) no slice is hosted and the floor is [Floor#none()] too.
/// [marked guess: a counted-set test stands in for #1720's lifecycle-tracker test; what settles it: a drain of a DEPARTING member
/// refused by the floor in an end-to-end run]
record DrainRoster(Supplier<Set<NodeId>> voters,
                   Supplier<Option<MembershipFsm>> fsm,
                   KVStore<AetherKey, AetherValue> kvStore,
                   Supplier<Option<SliceRowSource>> rows) {
    static DrainRoster drainRoster(Supplier<Set<NodeId>> voters,
                                   Supplier<Option<MembershipFsm>> fsm,
                                   KVStore<AetherKey, AetherValue> kvStore,
                                   Supplier<Option<SliceRowSource>> rows) {
        return new DrainRoster(voters, fsm, kvStore, rows);
    }

    Budget budget() {
        return Budget.budget(voters.get(), coreCounted());
    }

    TargetRole roleOf(NodeId target) {
        return voters.get()
                     .contains(target)
               ? TargetRole.CORE
               : roleOfNonVoter(target);
    }

    /// The floor carried for every TRACKED member (not DEAD, so a DEPARTING one included: it still hosts instances, G35 GAP1); only the
    /// capacity it is judged against is the counted members. A target that has left the membership is answered as held.
    Floor floorFor(NodeId target) {
        return tracked().contains(target)
               ? rows.get()
                     .map(source -> SliceOwnershipQuery.floorOf(kvStore,
                                                                source,
                                                                counted()))
                     .or(Floor.none())
               : Floor.none();
    }

    /// The life of `target` that membership holds as ended (G44, F3: a terminal fact is a level): the terminal incarnation of its Dead state, the
    /// same life the DEAD edge carried, read from that one state object (G45, M3: never a state read paired with a later life read); none when it is
    /// not DEAD or not tracked.
    Option<Long> deadLifeOf(NodeId target) {
        return fsm.get()
                  .flatMap(machine -> machine.deadLifeOf(target));
    }

    /// Every member membership holds as ended, with its life (G45): each read from its own Dead state object.
    Map<NodeId, Long> deadLives() {
        return fsm.get()
                  .map(MembershipFsm::deadLives)
                  .or(Map.of());
    }

    /// The time a commanded node may still be draining ([MembershipFsm#drainWindow]); none before the state machine exists, when no drain is commanded.
    TimeSpan drainWindow() {
        return fsm.get()
                  .map(MembershipFsm::drainWindow)
                  .or(TimeSpan.timeSpan(0).nanos());
    }

    private TargetRole roleOfNonVoter(NodeId target) {
        return committedRole(target).orElse(descriptorRole(target))
                            .map(DrainRoster::isWorkerLabel)
                            .or(false)
               ? TargetRole.WORKER
               : TargetRole.CORE;
    }

    private Option<String> committedRole(NodeId target) {
        return kvStore.get(ActivationDirectiveKey.activationDirectiveKey(target))
                      .filter(ActivationDirectiveValue.class::isInstance)
                      .map(ActivationDirectiveValue.class::cast)
                      .map(ActivationDirectiveValue::role);
    }

    private Option<String> descriptorRole(NodeId target) {
        return fsm.get()
                  .flatMap(machine -> machine.memberDescriptor(target))
                  .map(MemberDescriptor::role);
    }

    private static boolean isWorkerLabel(String role) {
        return Set.of("worker", "spot").contains(role.toLowerCase(Locale.ROOT));
    }

    private Set<NodeId> coreCounted() {
        return fsm.get()
                  .map(MembershipFsm::coreCountedMembers)
                  .or(Set.of());
    }

    private Set<NodeId> tracked() {
        return fsm.get()
                  .map(MembershipFsm::broadcastEligibleMembers)
                  .or(Set.of());
    }

    private Set<NodeId> counted() {
        return fsm.get()
                  .map(MembershipFsm::countedMembers)
                  .or(Set.of());
    }
}
