// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.ember;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import org.pragmatica.aether.api.ClusterEvent;
import org.pragmatica.aether.node.AetherNode;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.topology.ClusterStateNotification;
import org.pragmatica.consensus.topology.ObserverResumedNotification;
import org.pragmatica.consensus.topology.TopologyObserver;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.io.TimeSpan;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.aether.ember.EmberCluster.emberCluster;

/// #2306 — `QUORUM_LOST` is a statement about voters, through the REAL wiring of a node (`bindSelfIsVoter`,
/// the `ObserverResumedNotification` route), not a hand-built aggregator.
///
/// Five voters plus one node outside the voter roster (an observer, as an auto-heal replacement is while it joins).
///   - The observer is told it went passive: it publishes the WARNING `observer-consensus-lagging`, never `QUORUM_LOST`;
///     told it observes again, it publishes the INFO recovery `observer-consensus-resumed`.
///   - A lagging observer that is then promoted (ACTIVE) closes the warning with the same recovery.
///   - Two voters are killed: a voter majority remains, so a commit still succeeds (the observer in the cluster does
///     not turn a surviving majority into a loss); a killed voter's own shutdown is still published as CRITICAL
///     `QUORUM_LOST` (a node wired as an observer would publish the warning instead), and once the heal has settled no
///     survivor raises one. C-RV-4: the heal moves one voter per command (rabia.md 4.2 Way 2, C-RPLAN-2). It is
///     remove-first for a voter whose death is committed (O-1219-R) and add-first otherwise, so which comes first depends
///     on when each death commits: an add of the observer before a death commits passes through 6 voters with 2 of them
///     dead, 4 alive against a quorum of 4, and a survivor may honestly report that transient wedge (R3-01). Every
///     intermediate roster is transient; the END state is every live node seated (the observer and the replacement
///     core the leader's deficit provisioning starts among them) with no killed voter seated, since both deaths commit and
///     the floor of 3 allows both removals (#4281). The test waits for that end state on every live node, asserts that a commit succeeds, and then asserts that no survivor's event view holds a
///     survivor's `QUORUM_LOST` stamped between the settle and the commit's return (at least one consensus round). A loss
///     published after that commit is not pinned.
@PortBudget
class EmberObserverQuorumLossWiringTest {
    private static final int CLUSTER_SIZE = 5;
    private static final int SLOTS = 2 * CLUSTER_SIZE + 2;
    private static final int MGMT_OFFSET = 40;
    private static final int APP_HTTP_OFFSET = 80;
    private static final EmberTestPorts.Block PORTS = new EmberTestPorts.Block(EmberTestPorts.POOL_FIRST,
                                                                               EmberTestPorts.POOL_LAST,
                                                                               EmberTestPorts.POOL_STEP,
                                                                               SLOTS,
                                                                               MGMT_OFFSET,
                                                                               APP_HTTP_OFFSET);
    private static final TimeSpan START_BOUND = TimeSpan.timeSpan(180).seconds();
    private static final TimeSpan STOP_BOUND = TimeSpan.timeSpan(60).seconds();
    private EmberCluster cluster;

    @AfterEach
    void tearDown() {
        if (cluster != null) {
            cluster.stop().await(STOP_BOUND);
        }
    }

    @Test
    @Timeout(600)
    void observerPassive_raisesLagWarningNotQuorumLost_andVotersStillRaiseQuorumLost() {
        cluster = EmberTestPorts.startedCluster(PORTS,
                                                basePort -> emberCluster(CLUSTER_SIZE,
                                                                         basePort,
                                                                         basePort + MGMT_OFFSET,
                                                                         basePort + APP_HTTP_OFFSET,
                                                                         "obs"),
                                                START_BOUND);
        awaitCondition("leader", 90_000L, () -> cluster.getLeaderManagementPort().isPresent());
        var voterIds = cluster.allNodes().stream().map(n -> n.self().id()).toList();
        var observerId = cluster.addNode().await(START_BOUND).unwrap().id();
        var observer = cluster.getNode(observerId).unwrap();
        awaitCondition("observer joined", 60_000L, () -> cluster.allNodes().size() == CLUSTER_SIZE + 1);

        observer.route(ClusterStateNotification.passive());
        awaitCondition(() -> "observer-consensus-lagging for " + observerId + "; events: " + codesSeenBy(observer),
                       60_000L,
                       () -> hasWarning(observer, "observer-consensus-lagging", observerId));
        observer.route(ObserverResumedNotification.observerResumed(observer.self()));
        awaitCondition(() -> "observer-consensus-resumed for " + observerId + "; events: " + codesSeenBy(observer),
                       60_000L,
                       () -> hasWarning(observer, "observer-consensus-resumed", observerId));
        assertThat(quorumLossObservers(observer)).as("the observer's passive is not a quorum loss").doesNotContain(observerId);

        observer.route(ClusterStateNotification.passive());
        awaitCondition(() -> "second observer-consensus-lagging for " + observerId + "; events: " + codesSeenBy(observer),
                       60_000L,
                       () -> countWarnings(observer, "observer-consensus-lagging", observerId) >= 2);
        observer.route(ClusterStateNotification.active());
        awaitCondition(() -> "observer-consensus-resumed on promotion (ACTIVE) for " + observerId + "; events: " + codesSeenBy(observer),
                       60_000L,
                       () -> countWarnings(observer, "observer-consensus-resumed", observerId) >= 2);

        var leaderId = cluster.currentLeader().unwrap();
        var killed = voterIds.stream().filter(id -> !id.equals(leaderId)).limit(2).toList();

        killed.forEach(id -> assertThat(cluster.killNode(id, false).await(STOP_BOUND).isSuccess()).as("%s stops", id).isTrue());
        var survivors = List.copyOf(cluster.allNodes());

        awaitCondition(() -> "CRITICAL QuorumLost observed by a killed voter " + killed + "; saw " + quorumLossObservers(survivors.getFirst()),
                       120_000L,
                       () -> quorumLossObservers(survivors.getFirst()).stream().anyMatch(killed::contains));
        var survivorIds = survivors.stream().map(n -> n.self().id()).toList();

        // C-RV-4: the heal is remove-first for a committed-dead voter and add-first otherwise; an add before a death commits passes
        // through 6 voters / 4 alive (quorum 4), and a survivor's QUORUM_LOST inside that window is the spec's honest wedge, not a
        // defect. Wait for the END state (every live node, the observer and any provisioned replacement among them, installs
        // exactly the live nodes, so no killed voter is seated), then pin that no survivor reports a loss. The live set is read
        // per poll, not captured at the kill (#4281): the deficit provisioning adds a replacement core.
        awaitCondition(() -> "the heal settles: every live node installs exactly the live nodes; rosters " + installedByNode(cluster.allNodes()),
                       120_000L,
                       () -> healed(installedByNode(cluster.allNodes()), observerId.id()));
        var settledAt = System.currentTimeMillis();
        var committed = survivors.stream()
                                 .filter(AetherNode::isLeader)
                                 .findFirst()
                                 .orElse(survivors.getFirst())
                                 .<Object>apply(List.of(new KVCommand.Noop<AetherKey>(AetherKey.StreamPartitionOwnershipKey.streamPartitionOwnershipKey("obs",
                                                                                                                                                       0))))
                                 .await(TimeSpan.timeSpan(30).seconds());

        assertThat(committed.isSuccess()).as("the healed voters (the 3 surviving originals, the observer and any replacement): consensus still commits; " + committed).isTrue();
        // Read after the commit returns: the window since the settle spans at least one consensus round, and every survivor's
        // own events are read, not only the first's.
        survivors.forEach(node -> assertThat(quorumLossObservers(node, settledAt)).as("a voter majority survives: %s's view holds no survivor's quorum loss between the heal settling and the commit returning",
                                                                                      node.self().id())
                                                                                  .doesNotContainAnyElementsOf(survivorIds));
    }

    /// The mirror case (#2306), end to end: five voters plus a live observer outside the roster; the leader and two more
    /// voters are killed at once, leaving two voters of five plus the observer. The two survivors must detect the loss
    /// (their topology quorum bit drops, which pauses the engine) and must NOT commit. The observer is retired by the
    /// leader a few seconds after it joins, so the leader is killed first and the others follow at once; if the observer is
    /// already gone the test reports that precondition instead of passing vacuously. The three stops are issued together,
    /// not one after another (#4118): serial stops took ~4 s each, and in that window CoreVoterReconciler (TopologyAssembly,
    /// which auto-heal does not gate) committed the observer into the voter roster (3 of 5 voters then survived: a real
    /// quorum, and the test timed out on a false premise). The enforcer is Rabia itself: a promotion is a reconfiguration
    /// commit, which needs 3 of the 5 installed voters; once the three stops land together only 2 voters survive, so no
    /// promotion can commit. The roster precondition below reports a promotion that landed before the stops anyway. The flows that decide it are pinned
    /// deterministically by `TopologyObserverVoterQuorumTest` (the quorum numerator counts installed voters only);
    /// this test is the system-level check that no wired path lets an observer stand in for a missing voter.
    @Test
    @Timeout(600)
    void twoVotersPlusAnObserver_detectTheLossAndPause_andDoNotCommit() {
        cluster = EmberTestPorts.startedCluster(PORTS,
                                                basePort -> emberCluster(CLUSTER_SIZE,
                                                                         basePort,
                                                                         basePort + MGMT_OFFSET,
                                                                         basePort + APP_HTTP_OFFSET,
                                                                         "mir"),
                                                START_BOUND);
        awaitCondition("leader", 90_000L, () -> cluster.getLeaderManagementPort().isPresent());
        var voterIds = cluster.allNodes().stream().map(n -> n.self().id()).toList();
        var leaderId = cluster.currentLeader().unwrap();
        var observerId = cluster.addNode().await(START_BOUND).unwrap().id();

        var killed = new java.util.ArrayList<String>();

        killed.add(leaderId);
        voterIds.stream().filter(id -> !id.equals(leaderId)).limit(2).forEach(killed::add);
        stopTogether(killed);
        var survivors = List.copyOf(cluster.allNodes());
        var survivingVoters = survivors.stream().filter(n -> voterIds.contains(n.self().id())).toList();

        assertThat(survivors.stream().map(n -> n.self().id()).toList())
            .as("precondition: the observer is still alive beside the two surviving voters")
            .contains(observerId);
        assertThat(survivingVoters).as("two voters survive").hasSize(2);
        assertThat(survivingVoters.stream().flatMap(n -> n.topologyManager().coreNodes().stream()).map(id -> id.id()).toList())
            .as("observer promoted before the stops landed: it is in the voter roster (that would leave 3 of 5 voters, a real quorum)")
            .doesNotContain(observerId);
        awaitCondition(() -> "both surviving voters report no quorum; states=" + survivingVoters.stream().map(n -> n.self().id() + "=" + inQuorum(n)).toList(),
                       90_000L,
                       () -> survivingVoters.stream().noneMatch(EmberObserverQuorumLossWiringTest::inQuorum));
        var key = AetherKey.StreamPartitionOwnershipKey.streamPartitionOwnershipKey("mir", 0);
        var committed = survivingVoters.getFirst().<Object>apply(List.of(new KVCommand.Noop<AetherKey>(key))).await(TimeSpan.timeSpan(20).seconds());

        assertThat(committed.isSuccess()).as("2 voters of 5 plus an observer must not commit; " + committed).isFalse();
    }

    private void stopTogether(List<String> ids) {
        var stops = ids.stream().map(id -> cluster.killNode(id, false)).toList();

        var stopped = Promise.allOf(stops).await(STOP_BOUND);

        assertThat(stopped.isSuccess()).as("the stops complete within the bound; " + stopped).isTrue();
        stopped.onSuccess(results -> assertThat(results).as("every node stops").allMatch(Result::isSuccess));
    }

    private static boolean inQuorum(AetherNode node) {
        return node.topologyManager() instanceof TopologyObserver observer && observer.inQuorum().getAsBoolean();
    }

    private static boolean hasWarning(AetherNode node, String code, String subject) {
        return events(node).stream()
                           .anyMatch(e -> e instanceof ClusterEvent.OperatorWarning && code.equals(e.details().get("code"))
                                          && subject.equals(e.details().get("subject")));
    }

    private static long countWarnings(AetherNode node, String code, String subject) {
        return events(node).stream()
                           .filter(e -> e instanceof ClusterEvent.OperatorWarning && code.equals(e.details().get("code"))
                                        && subject.equals(e.details().get("subject")))
                           .count();
    }

    private static List<String> quorumLossObservers(AetherNode node) {
        return quorumLossObservers(node, 0L);
    }

    /// The nodes that published a CRITICAL `QUORUM_LOST` stamped after `sinceMillis` (the event's HLC physical time).
    private static List<String> quorumLossObservers(AetherNode node, long sinceMillis) {
        return events(node).stream()
                           .filter(e -> e instanceof ClusterEvent.QuorumLost)
                           .filter(e -> e.severity() == ClusterEvent.Severity.CRITICAL)
                           .filter(e -> e.at().physicalMillis() > sinceMillis)
                           .map(e -> e.details().get("observedBy"))
                           .toList();
    }

    /// The heal has reached its end state: every live node installs exactly the live nodes, so no killed voter holds a seat
    /// and no live core waits outside the roster. `installedByLiveNode` maps each node live at the poll to its installed roster;
    /// the observer must be among them, so an empty or observer-less view is never a settled heal.
    /// The kill-time survivors are NOT the end state (#4281): when both deaths commit before the observer is added, the three
    /// remaining voters plus the observer are no full selection of the desired 5 (`CoreVoterReconciler#selectVoters`), so the
    /// observer is seated only beside the replacement the leader's deficit provisioning starts, and when the observer is added
    /// first, the four survivors hold only until that replacement is seated. Both orders are pinned by
    /// `EmberObserverHealTrajectoryTest` over the production reconciler.
    static boolean healed(Map<String, Set<String>> installedByLiveNode, String observerId) {
        return installedByLiveNode.containsKey(observerId)
               && installedByLiveNode.values().stream().allMatch(installedByLiveNode.keySet()::equals);
    }

    /// Each node's installed voter roster, by node id.
    private static Map<String, Set<String>> installedByNode(List<AetherNode> nodes) {
        return nodes.stream()
                    .collect(Collectors.toUnmodifiableMap(node -> node.self().id(),
                                                          node -> EmberNodeReplacementTest.installedVoters(node)
                                                                                          .stream()
                                                                                          .map(NodeId::id)
                                                                                          .collect(Collectors.toUnmodifiableSet())));
    }

    private static List<String> codesSeenBy(AetherNode node) {
        return events(node).stream().map(e -> e.getClass().getSimpleName() + "/" + e.details().get("code")).toList();
    }

    private static List<ClusterEvent> events(AetherNode node) {
        return node.eventAggregator().events().await().or(List.of());
    }

    private static void awaitCondition(String what, long budgetMs, BooleanSupplier condition) {
        awaitCondition(() -> what, budgetMs, condition);
    }

    private static void awaitCondition(Supplier<String> what, long budgetMs, BooleanSupplier condition) {
        var deadline = System.currentTimeMillis() + budgetMs;

        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            sleepQuietly(500L);
        }
        throw new AssertionError("timed out: " + what.get());
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
