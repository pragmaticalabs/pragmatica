// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster.fsm2;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.pragmatica.aether.deployment.cluster.DeploymentAtomicity;
import org.pragmatica.aether.deployment.cluster.fsm2.ClusterInput.KvPut;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.NodeRecordKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceDesiredKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceObservedKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ActivationDirectiveValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DepartureState;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeDepartureValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeRecordValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceGoal;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceObservedState;
import org.pragmatica.aether.slice.kvstore.BootToken;
import org.pragmatica.aether.slice.kvstore.NodePhase;
import org.pragmatica.aether.slice.kvstore.NodeRecordRole;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;

import org.junit.jupiter.api.Test;

import static org.pragmatica.aether.deployment.cluster.fsm2.Fixtures.*;
import static org.assertj.core.api.Assertions.assertThat;


/// #4509: a core that a leader recorded as DEPARTED becomes the leader itself. No ping of its own reaches it, so no answer can join it, and it
/// must not hold itself DEPARTED until the core-suspicion window is over: a leader is alive by the fact that its FSM is active.
class LeaderOwnRowTest {
    private static final Set<NodeId> ALL_CORES = Set.of(CORE_1, CORE_2, CORE_3);
    private static final long TOKEN_2 = 0x2222L;
    private static final long TOKEN_3 = 0x3333L;
    private static final long RESTARTED_TOKEN_3 = 0x3334L;
    private static final long BEFORE_SUSPICION_MS = 60_000L;
    private static final SliceObservedKey PEER_ROW = new SliceObservedKey(CORE_2, ORDERS);
    private static final SliceDesiredKey OWN_GOAL = new SliceDesiredKey(CORE_3, ORDERS);

    /// leader-1 is active with one instance on each core, and removes `lost`.
    private static MbWorld earlierLeaderRemoves(NodeId... lost) {
        var earlier = MbWorld.world(CORE_1, CORE_2, CORE_3);

        admitPeers(earlier);
        earlier.admit(CORE_3, TOKEN_3);
        earlier.target(ORDERS, 3, "CORE_ONLY");
        ALL_CORES.forEach(node -> earlier.directive(node, ActivationDirectiveValue.core())
                                         .instance(node, ORDERS, SliceGoal.ACTIVE, SliceObservedState.ACTIVE, gen(1), earlier.tokens.tokenOf(node)));
        earlier.seams(s -> s.withCoreView(Option.some(ALL_CORES)))
               .activate()
               .refreshSeams(s -> s.withCoreView(Option.some(remaining(lost))));
        Stream.of(lost).forEach(node -> earlier.h.deliver(new ClusterInput.NodeRemoved(node)));
        assertThat(lost).as("precondition")
                        .allSatisfy(node -> assertThat(stateOf(earlier, node)).isEqualTo(Option.some(DepartureState.DEPARTED)));
        assertThat(earlier.present(OWN_GOAL)).as("precondition: the departure removed the goal").isFalse();

        return earlier;
    }

    /// core-3, running as the process `token`, is elected over the state `earlier` committed. As in production, its settings carry its own boot
    /// token and its token source knows the peers only: it reads 0 for core-3 itself.
    private static MbWorld elected(MbWorld earlier, long token) {
        var next = new MbWorld(Settings.settings(CORE_3, DeploymentAtomicity.ALL_OR_NOTHING, Set.of(), bounds())
                                       .withProcess(process(token)));

        admitPeers(next);
        next.admit(CORE_3, 0L);
        assertThat(next.tokens.tokenOf(CORE_3)).as("precondition: the token source does not know the leader").isZero();
        earlier.h.snapshot().entries().forEach(entry -> copy(next, entry));
        next.h.seedQuietly(new SliceObservedKey(CORE_3, ORDERS), row(SliceObservedState.ACTIVE, 2L, gen(1), process(TOKEN_3)));
        next.h.commitLeader(CORE_3, 2L);
        next.seams(s -> s.withCountedCores(ALL_CORES).withReady(ALL_CORES).withCoreView(Option.some(ALL_CORES)));

        return next;
    }

    /// The production order: leader-1 is active and removes core-3; then core-3, running as the process `token`, is elected and activated.
    private static MbWorld departedCoreBecomesLeader(long token) {
        return activated(elected(earlierLeaderRemoves(CORE_3), token));
    }

    private static MbWorld activated(MbWorld w) {
        w.activate();
        assertThat(w.h.isActive()).isTrue();

        return w;
    }

    private static void admitPeers(MbWorld w) {
        w.admit(CORE_1, 0x1111L);
        w.admit(CORE_2, TOKEN_2);
    }

    private static Set<NodeId> remaining(NodeId... lost) {
        return ALL_CORES.stream()
                        .filter(node -> !Set.of(lost).contains(node))
                        .collect(Collectors.toSet());
    }

    private static void copy(MbWorld to, KvPut entry) {
        to.h.seedQuietly(entry.key(), entry.value());
    }

    private static Option<DepartureState> stateOf(MbWorld w, NodeId node) {
        return w.recordOf(node).map(NodeDepartureValue::state);
    }

    private static Option<Long> epochOf(MbWorld w, NodeId node) {
        return w.recordOf(node).map(NodeDepartureValue::epoch);
    }

    private static Option<Long> processOf(MbWorld w, NodeId node) {
        return w.recordOf(node).map(record -> record.process().bootToken());
    }

    /// A node record is fenced: only a leader's transaction writes it, a bare put is refused.
    private static void commitMembershipDeparture(MbWorld w) {
        var key = NodeRecordKey.nodeRecordKey(CORE_3);
        var departure = new KVCommand.Mutation<AetherKey, AetherValue>(key, Option.none(), Option.some(departedByMembership()));

        w.h.applyCommand(new KVCommand.LeaderTransaction<AetherKey, AetherValue>(key,
                                                                                 "membership-departure",
                                                                                 w.h.committedLeader().unwrap(),
                                                                                 List.of(),
                                                                                 List.of(departure)));
        assertThat(w.present(key)).as("precondition: the membership record is committed").isTrue();
    }

    private static NodeRecordValue departedByMembership() {
        return NodeRecordValue.nodeRecordValue(1L,
                                               NodePhase.DEPARTED,
                                               NodeRecordRole.CORE,
                                               Option.none(),
                                               Option.none(),
                                               Option.none(),
                                               Option.some(BootToken.bootToken(TOKEN_3)),
                                               Option.none(),
                                               Option.none(),
                                               Option.none(),
                                               0L,
                                               0,
                                               Option.none());
    }

    // Red when: a leader holds itself DEPARTED after its activation, so its own instance is not placed again until coreSuspicion.
    @Test
    void aCoreRecordedAsDeparted_countsItself_onceItIsTheActiveLeader() {
        var earlier = earlierLeaderRemoves(CORE_3);
        var w = activated(elected(earlier, TOKEN_3));

        assertThat(w.counts(CORE_3)).as("the leader counts itself").isTrue();
        assertThat(w.present(OWN_GOAL)).as("its goal is back with no time elapsed").isTrue();
        assertThat(stateOf(w, CORE_3)).isEqualTo(Option.some(DepartureState.ADMITTED));
        assertThat(epochOf(w, CORE_3)).as("the epoch after the departure").isEqualTo(epochOf(earlier, CORE_3).map(epoch -> epoch + 1));
        assertThat(processOf(w, CORE_3)).isEqualTo(Option.some(TOKEN_3));
    }

    // Red when: the leader takes its own process from the token source, which does not know it, so a record or a row of its previous process
    // reads as its own.
    @Test
    void aRestartedCore_whoseRecordNamesItsPreviousProcess_admitsItself() {
        var earlier = earlierLeaderRemoves(CORE_3);
        var w = activated(elected(earlier, RESTARTED_TOKEN_3));

        assertThat(stateOf(w, CORE_3)).isEqualTo(Option.some(DepartureState.ADMITTED));
        assertThat(epochOf(w, CORE_3)).as("the epoch after the departure").isEqualTo(epochOf(earlier, CORE_3).map(epoch -> epoch + 1));
        assertThat(processOf(w, CORE_3)).as("the running process").isEqualTo(Option.some(RESTARTED_TOKEN_3));
        assertThat(w.counts(CORE_3)).as("the leader counts itself").isTrue();
        assertThat(Rows.current(w.h.model(), MbWorld.pair(CORE_3, ORDERS)).filter(row -> row.incarnation().bootToken() == TOKEN_3))
            .as("a row of the previous process does not count")
            .isEqualTo(Option.none());
    }

    // Red when: the leader joins itself although its committed membership record in the snapshot says it departed.
    @Test
    void aLeader_whoseMembershipRecordDepartedBeforeTheActivation_doesNotJoinItself() {
        var w = elected(earlierLeaderRemoves(CORE_3), TOKEN_3);

        commitMembershipDeparture(w);
        activated(w);
        assertStaysDeparted(w);
    }

    // Red when: the self join outlives a membership departure that is committed after the activation.
    @Test
    void aLeader_whoseMembershipRecordDepartsAfterTheActivation_isNoLongerCounted() {
        var w = departedCoreBecomesLeader(TOKEN_3);

        assertThat(w.counts(CORE_3)).as("precondition: it joined itself").isTrue();
        commitMembershipDeparture(w);
        w.h.drain();
        assertStaysDeparted(w);
    }

    private static void assertStaysDeparted(MbWorld w) {
        assertThat(w.h.model().membership.committed(CORE_3)).as("precondition: the membership record is known").isEqualTo(Option.some(departedByMembership()));
        assertDeparted(w);
        w.h.advance(BEFORE_SUSPICION_MS);
        assertDeparted(w);
    }

    private static void assertDeparted(MbWorld w) {
        assertThat(w.h.model().joined.contains(CORE_3)).as("the leader is not joined").isFalse();
        assertThat(w.counts(CORE_3)).as("the leader does not count itself").isFalse();
        assertThat(stateOf(w, CORE_3)).isEqualTo(Option.some(DepartureState.DEPARTED));
    }

    // Red when: a node that is itself draining joins itself at activation: its departure is superseded and callers are routed to it again, although it
    // accepts no new work and exits.
    @Test
    void aDrainingLeader_doesNotJoinItself() {
        var earlier = earlierLeaderRemoves(CORE_3);
        var w = elected(earlier, TOKEN_3);

        w.seams(s -> s.withDraining(Set.of(CORE_3)));
        activated(w);
        assertDeparted(w);
        assertThat(w.recordOf(CORE_3)).as("its record is not superseded").isEqualTo(earlier.recordOf(CORE_3));
        assertThat(w.present(OWN_GOAL)).as("it gets no slice").isFalse();
    }

    // Red when: the self join reaches another core, so a core that may be dead is counted, or loses its rows, before its window resolves.
    @Test
    void anotherDepartedCore_thatDidNotAnswer_isLeftAsItIs() {
        var earlier = earlierLeaderRemoves(CORE_2, CORE_3);
        var w = elected(earlier, TOKEN_3);

        w.h.seedQuietly(PEER_ROW, row(SliceObservedState.ACTIVE, 2L, gen(1), process(TOKEN_2)));
        activated(w);
        assertPeerUntouched(w, earlier);
        w.h.advance(BEFORE_SUSPICION_MS);
        assertPeerUntouched(w, earlier);
        assertThat(w.counts(CORE_3)).as("the leader counts itself").isTrue();
    }

    private static void assertPeerUntouched(MbWorld w, MbWorld earlier) {
        assertThat(w.counts(CORE_2)).as("core-2 answered nothing").isFalse();
        assertThat(w.recordOf(CORE_2)).as("its record is not superseded").isEqualTo(earlier.recordOf(CORE_2));
        assertThat(w.present(PEER_ROW)).as("its row stays until its window resolves").isTrue();
    }
}
