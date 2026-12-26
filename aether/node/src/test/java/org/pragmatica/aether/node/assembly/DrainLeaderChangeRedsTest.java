// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.assembly;

import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

import org.pragmatica.aether.deployment.DeploymentMap;
import org.pragmatica.aether.deployment.cluster.ClusterTopologyManager;
import org.pragmatica.aether.deployment.cluster.DrainReason;
import org.pragmatica.aether.deployment.cluster.MembershipLiveness;
import org.pragmatica.aether.environment.AutoHealConfig;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.ClusterPhase;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.LeaderValue;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.drain.AcceptId;
import org.pragmatica.consensus.drain.OpenDrain;
import org.pragmatica.consensus.net.NodeInfo;
import org.pragmatica.consensus.topology.TopologyConfig;
import org.pragmatica.consensus.topology.TopologyObserver;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.net.tcp.NodeAddress;

import org.awaitility.core.ConditionTimeoutException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.BOUND;
import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.queueTargets;
import static org.pragmatica.consensus.NodeId.nodeId;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;


/// #3413 G43 (reds first): the manager's open entries survive a leader change. A manager attempt is held by the manager ROLE, not the leader
/// instance: the next leader derives its held attempts from the committed ledger, and a deactivating leader issues no END (a node that lost
/// authority does not end entries). Driven in PRODUCTION ORDER: two real `ClusterTopologyManager`s (the old and the next leader) over their own
/// real `TopologyDrains` and `DrainLedgerWriter`, sharing the one ledger of [LedgerIssuerHarness]; the old leader's writer loses its committed
/// authority when it is killed, as the writer reads it in production (`NotActive`). Each red names its input; each control differs only by it.
class DrainLeaderChangeRedsTest {
    private static final NodeId SELF = nodeId("node-self").unwrap();
    private static final NodeId TARGET = nodeId("node-d").unwrap();
    private static final Duration LONG_ENOUGH = Duration.ofSeconds(8);
    private static final AutoHealConfig SHORT_GRACE = AutoHealConfig.DEFAULT.withProvisioningTimeout(timeSpan(3).seconds());

    private final LedgerIssuerHarness h = LedgerIssuerHarness.withBriefDrainWindow();
    private final AtomicReference<Option<LeaderValue>> oldAuthority = new AtomicReference<>(Option.some(LedgerIssuerHarness.LEADER));
    private final AtomicInteger oldApplies = new AtomicInteger();
    private ClusterTopologyManager oldLeader;
    private ClusterTopologyManager nextLeader;

    @AfterEach
    void tearDown() {
        if (oldLeader != null) {
            oldLeader.deactivate();
        }

        if (nextLeader != null) {
            nextLeader.deactivate();
        }
    }

    /// Red when: the leader is killed between a manager ACCEPT and its END for a live target, and the next leader's activation holds nothing:
    /// the entry (unstarted, so the next leader's started-entry reads do not see it) is open until the target's terminal fact.
    @Test
    void i_leaderKilledBetweenAcceptAndEnd_theNextLeaderEndsTheEntry() {
        acceptedUnderTheOldLeader(SHORT_GRACE);
        kill();
        nextLeader = leaderOf(SHORT_GRACE, new AtomicInteger());
        assertThat(queueTargets(h.ledger())).as("instrument: the entry is open when the next leader activates").containsExactly(TARGET);
        assertThat(within(LONG_ENOUGH,
                          () -> queueTargets(h.ledger()).isEmpty())).as("i (G43): the next leader must hold the manager entry and END it at its grace; "
                                                                       + "ledger still holds " + queueTargets(h.ledger()) + " after " + LONG_ENOUGH)
                  .isTrue();
    }

    /// Control: the same entry and grace, no leader change: the one leader's grace END ends it.
    @Test
    void iControl_noLeaderChange_theLeaderEndsTheEntryAtGrace() {
        acceptedUnderTheOldLeader(SHORT_GRACE);
        assertThat(within(LONG_ENOUGH,
                          () -> queueTargets(h.ledger()).isEmpty())).as("control: the grace END ended the entry, ledger holds " + queueTargets(h.ledger()))
                  .isTrue();
    }

    /// Red when: the next leader's drainNode of the target (a live node, entry open) mints a new attempt and the ledger refuses it as another
    /// attempt's entry (`NotHeld`); it must be admitted as the same attempt: one entry, the original id.
    @Test
    void ii_nextLeadersDrainNode_isAdmittedAsTheSameAttempt() {
        var original = acceptedUnderTheOldLeader(AutoHealConfig.DEFAULT);

        kill();
        nextLeader = leaderOf(AutoHealConfig.DEFAULT, new AtomicInteger());
        var answer = nextLeader.drainNode(TARGET, DrainReason.OPERATOR_COMMAND).await(BOUND);

        assertThat(answer.isSuccess()).as("ii (G43): the next leader's drainNode must be admitted, never NotHeld; answer: " + answer).isTrue();
        assertThat(acceptIds()).as("ii (G43): one entry, the original attempt's id").containsExactly(original);
    }

    /// Control: the same second drainNode on the one leader joins its attempt: admitted, one entry, the original id.
    @Test
    void iiControl_sameLeadersSecondDrainNode_isAdmittedAsTheSameAttempt() {
        var original = acceptedUnderTheOldLeader(AutoHealConfig.DEFAULT);

        assertThat(oldLeader.drainNode(TARGET, DrainReason.OPERATOR_COMMAND).await(BOUND).isSuccess()).as("control: the join is admitted").isTrue();
        assertThat(acceptIds()).containsExactly(original);
    }

    /// Red when: a leader that is deactivated (its authority intact, so an END would commit) issues the END of its entry: a node that lost
    /// authority does not end entries, the next leader holds them.
    @Test
    void iii_deactivatingLeader_issuesNoEnd() {
        acceptedUnderTheOldLeader(AutoHealConfig.DEFAULT);
        assertThat(oldApplies.get()).as("instrument: one ledger transaction so far, the ACCEPT").isEqualTo(1);
        oldLeader.deactivate();
        await().pollDelay(Duration.ofSeconds(1))
               .atMost(Duration.ofSeconds(5))
               .untilAsserted(() -> assertThat(oldApplies.get()).as("iii (G43): the deactivation submitted an END; the ledger holds "
                                                                    + queueTargets(h.ledger())).isEqualTo(1));
        assertThat(queueTargets(h.ledger())).as("iii (G43): the entry stays open for the next leader").containsExactly(TARGET);
    }

    private AcceptId acceptedUnderTheOldLeader(AutoHealConfig config) {
        h.admitted(TARGET, 7L);
        oldLeader = manager(config, h.topologyDrainsOver(writerOf(oldAuthority::get, oldApplies)));
        activate(oldLeader);
        assertThat(oldLeader.drainNode(TARGET, DrainReason.OPERATOR_COMMAND).await(BOUND).isSuccess()).as("instrument: the manager's ACCEPT committed").isTrue();
        assertThat(queueTargets(h.ledger())).as("instrument: the entry is open").containsExactly(TARGET);

        return acceptIds().getFirst();
    }

    private void kill() {
        oldAuthority.set(Option.none());
        oldLeader.deactivate();
    }

    private ClusterTopologyManager leaderOf(AutoHealConfig config, AtomicInteger applies) {
        var manager = manager(config, h.topologyDrainsOver(writerOf(() -> Option.some(LedgerIssuerHarness.LEADER), applies)));

        activate(manager);

        return manager;
    }

    private void activate(ClusterTopologyManager manager) {
        manager.setRetirementRefusal(_ -> Option.none());
        manager.setDrainLedgerReader(h::ledger);
        manager.activate();
    }

    private DrainLedgerWriter writerOf(Supplier<Option<LeaderValue>> authority, AtomicInteger applies) {
        return DrainLedgerWriter.drainLedgerWriter(h::ledger, authority, counting(applies), h.tokens, h.registry, h.membership());
    }

    private Function<List<KVCommand<AetherKey>>, Promise<List<Object>>> counting(AtomicInteger applies) {
        return commands -> {
            applies.incrementAndGet();

            return h.applier().apply(commands);
        };
    }

    private List<AcceptId> acceptIds() {
        return h.ledger().map(ledger -> ledger.queue().stream().map(OpenDrain::acceptId).toList()).or(List.of());
    }

    private static boolean within(Duration window, BooleanSupplier condition) {
        try {
            await().atMost(window).until(condition::getAsBoolean);

            return true;
        } catch (ConditionTimeoutException _) {
            return false;
        }
    }

    private static ClusterTopologyManager manager(AutoHealConfig autoHeal, TopologyDrains drains) {
        return manager(autoHeal, drains, _ -> {});
    }

    /// The real manager over `drains`; `fsmCall` is what an accepted drain tells membership.
    static ClusterTopologyManager manager(AutoHealConfig autoHeal, TopologyDrains drains, Consumer<NodeId> fsmCall) {
        var self = NodeInfo.nodeInfo(SELF, NodeAddress.nodeAddress("localhost", 5000).unwrap());
        var peer = NodeInfo.nodeInfo(nodeId("node-a").unwrap(), NodeAddress.nodeAddress("localhost", 5001).unwrap());
        var config = new TopologyConfig(SELF, 5, timeSpan(60).seconds(), timeSpan(1).seconds(), List.of(self, peer));
        var snapshots = new DrainEntryOwnershipTest.EmptySnapshotSource();
        var router = DrainEntryOwnershipTest.quietRouter();
        var observer = TopologyObserver.topologyObserver(config, router, snapshots, TopologyObserver.NEVER_DECOMMISSIONED, router).unwrap();
        var liveness = MembershipLiveness.membershipLiveness(Set::of, Set::of, _ -> false, _ -> false, Set::of, () -> 5, _ -> Option.none());

        return ClusterTopologyManager.clusterTopologyManager(observer,
                                                             new DrainEntryOwnershipTest.SwitchableLifecycle(new AtomicBoolean(false)),
                                                             autoHeal,
                                                             DeploymentMap.deploymentMap(),
                                                             snapshots,
                                                             DrainEntryOwnershipTest::clusterConfig,
                                                             _ -> Promise.success(List.of()),
                                                             () -> ClusterPhase.NORMAL,
                                                             drains.sink(fsmCall),
                                                             drains::clear,
                                                             Option::none,
                                                             liveness);
    }
}
