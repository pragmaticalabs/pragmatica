package org.pragmatica.consensus.rabia;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.rabia.RabiaProtocolMessage.Synchronous.Propose;
import org.pragmatica.consensus.rabia.RabiaEngineTest.TestCommand;
import org.pragmatica.lang.Promise;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// O-1219-R (owner 2026-12-19), C-RAB-R1.am1 and .am2: the engine side of a dead-voter shrink at N=5, through real
/// `RabiaEngine`s on the seeded reorder-and-duplicate schedule. Voters 3 and 4 are crash-stopped, so the three live voters
/// are exactly the quorum of the five-voter roster and of every roster the shrink passes through.
class RabiaDeadVoterShrinkTest {
    private static final int SEEDS = 6;
    /// The bound on a client op submitted during an in-flight shrink, in pump steps (one delivery each). Basis: a slot at
    /// three live voters is at most 3 senders x 4 receivers x 4 messages (propose, two ballots, decision) = 48 deliveries,
    /// plus one in eight duplicated; the shrink's slot, the op's slot and one null slot from a split proposal are about 160.
    /// 2,000 steps is over ten times that, so only a stall (a slot that never decides) exhausts it.
    private static final int OP_BOUND_STEPS = 2_000;
    /// Pump steps run while the two proposers cannot hear each other: enough for the third voter to receive both
    /// proposals and both requests, and for any slot that could decide without the held traffic to decide.
    private static final int HOLD_STEPS = 400;

    private final List<ScheduledCluster> clusters = new ArrayList<>();

    @AfterEach
    void stopClusters() {
        clusters.forEach(ScheduledCluster::stop);
    }

    private ScheduledCluster fiveWithTwoDead(int seed) {
        var cluster = new ScheduledCluster(5, seed);

        clusters.add(cluster);
        cluster.start();
        cluster.kill(3);
        cluster.kill(4);
        return cluster;
    }

    private static ClusterConfig without(ScheduledCluster cluster, NodeId... leavers) {
        return new ClusterConfig(cluster.members.stream().filter(node -> !List.of(leavers).contains(node)).toList());
    }

    private static long epochOf(ScheduledCluster cluster, int index) {
        return cluster.engines.get(index).voterConfiguration().unwrap().epoch();
    }

    /// C-RAB-R1.am1 must-fail: two removals of two dead voters requested concurrently by two proposers against base epoch
    /// 0. Exactly one commits at epoch 0; the other is not decided at that epoch (its caller is answered, never left
    /// waiting), the proposer re-evaluates it at epoch 1, and both voters end up removed. No null-decision livelock.
    @Test
    void twoShrinksAtOneBaseEpoch_fromTwoProposers_oneCommits_theOtherAtTheNextEpoch_bothRemoved() {
        for (int seed = 0; seed < SEEDS; seed++) {
            var cluster = fiveWithTwoDead(seed);
            var three = cluster.members.get(3);
            var four = cluster.members.get(4);
            var first = cluster.engines.get(0).reconfigure(without(cluster, three));
            var second = cluster.engines.get(1).reconfigure(without(cluster, four));

            cluster.pumpUntil(() -> first.isResolved() && second.isResolved());

            var installed = cluster.engines.get(0).voterConfiguration().unwrap();

            assertThat(installed.epoch()).as("seed %s: one shrink decided at base epoch 0", seed).isEqualTo(1);
            assertThat(installed.members()).as("seed %s: exactly one dead voter left at epoch 1", seed).hasSize(4);
            assertThat(List.of(first.await().isSuccess(), second.await().isSuccess()))
                .as("seed %s: one request committed, the other answered without committing", seed)
                .containsExactlyInAnyOrder(true, false);

            var remaining = installed.contains(three) ? three : four;
            var reEvaluated = cluster.engines.get(0).reconfigure(without(cluster, three, four));

            cluster.pumpUntil(() -> reEvaluated.isResolved() && List.of(0, 1, 2).stream().allMatch(index -> epochOf(cluster, index) == 2));

            assertThat(reEvaluated.await().isSuccess()).as("seed %s: the held removal of %s commits at epoch 1", seed, remaining).isTrue();
            assertThat(cluster.engines.get(0).voterConfiguration().unwrap().members())
                .as("seed %s: both dead voters removed", seed)
                .containsExactlyInAnyOrder(cluster.members.get(0), cluster.members.get(1), cluster.members.get(2));
            assertCommits(cluster, "after-both-shrinks-" + seed);
        }
    }

    /// C-RAB-R1.am1, the interleaving TLC found (RabiaCore `ReplicaProposeReconfig` picks any held target, so two shrinks
    /// at one base epoch can split every slot until MaxSlot): both removals are proposed before either proposer has seen
    /// the other's, and the traffic between the two proposers is held while the third voter takes both. Their first slot
    /// carries two different reconfigurations and cannot decide either; once the traffic is released every voter carries
    /// the one `preferredOver` picks, so a later slot decides it at base epoch 0, the loser is answered SUPERSEDED, and its
    /// removal commits when re-proposed at epoch 1.
    @Test
    void twoShrinksAtOneBaseEpoch_bothProposedBeforeEitherProposerSeesTheOther_theSplitSlotConverges_bothRemoved() {
        for (int seed = 0; seed < SEEDS; seed++) {
            var cluster = fiveWithTwoDead(seed);
            var three = cluster.members.get(3);
            var four = cluster.members.get(4);

            cluster.held = delivery -> delivery.source() < 2 && delivery.target() < 2;
            cluster.sent.clear();

            var first = cluster.engines.get(0).reconfigure(without(cluster, three));
            var second = cluster.engines.get(1).reconfigure(without(cluster, four));

            cluster.settle();
            assertThat(proposedTargets(cluster, 0)).as("seed %s: voter 0 proposed its own removal before hearing voter 1", seed)
                                                   .containsExactly(targetOf(cluster, three));
            assertThat(proposedTargets(cluster, 1)).as("seed %s: voter 1 proposed its own removal before hearing voter 0", seed)
                                                   .containsExactly(targetOf(cluster, four));
            assertThat(cluster.pumpBounded(() -> false, HOLD_STEPS)).isNegative();
            assertThat(List.of(0, 1, 2).stream().map(index -> epochOf(cluster, index)).toList())
                .as("seed %s: no slot decides while the proposers cannot hear each other", seed)
                .containsOnly(0L);

            cluster.releaseHeldInOrder();
            cluster.pumpUntil(() -> first.isResolved() && second.isResolved());

            var installed = cluster.engines.get(0).voterConfiguration().unwrap();

            assertThat(proposalSlotsAtEpochZero(cluster)).as("seed %s: the split slot decided neither shrink", seed).isGreaterThan(1);
            assertThat(installed.epoch()).as("seed %s: one shrink decided at base epoch 0", seed).isEqualTo(1);
            assertThat(installed.members()).as("seed %s: exactly one dead voter left at epoch 1", seed).hasSize(4);
            assertThat(List.of(first.await().isSuccess(), second.await().isSuccess()))
                .as("seed %s: one request committed, the other answered without committing", seed)
                .containsExactlyInAnyOrder(true, false);

            var reEvaluated = cluster.engines.get(0).reconfigure(without(cluster, three, four));

            cluster.pumpUntil(() -> reEvaluated.isResolved() && List.of(0, 1, 2).stream().allMatch(index -> epochOf(cluster, index) == 2));

            assertThat(reEvaluated.await().isSuccess()).as("seed %s: the held removal commits at epoch 1", seed).isTrue();
            assertThat(cluster.engines.get(0).voterConfiguration().unwrap().members())
                .as("seed %s: both dead voters removed", seed)
                .containsExactlyInAnyOrder(cluster.members.get(0), cluster.members.get(1), cluster.members.get(2));
            assertCommits(cluster, "after-split-shrinks-" + seed);
        }
    }

    /// The roster targets voter `index` carried on the proposals it sent since the last clear.
    private static Set<Set<NodeId>> proposedTargets(ScheduledCluster cluster, int index) {
        return proposalsOf(cluster, index).map(Propose::reconfiguration)
                                          .flatMap(command -> command.map(ReconfigurationCommand::target).stream())
                                          .map(target -> Set.copyOf(target.members()))
                                          .collect(Collectors.toSet());
    }

    /// The slots voter 0 proposed in while the roster was still at epoch 0.
    private static long proposalSlotsAtEpochZero(ScheduledCluster cluster) {
        return proposalsOf(cluster, 0).filter(propose -> propose.epoch() == 0)
                                      .map(Propose::phase)
                                      .distinct()
                                      .count();
    }

    private static Stream<Propose<?>> proposalsOf(ScheduledCluster cluster, int index) {
        return cluster.sent.stream()
                           .filter(message -> message instanceof Propose<?> propose && propose.sender().equals(cluster.members.get(index)))
                           .map(message -> (Propose<?>) message);
    }

    private static Set<NodeId> targetOf(ScheduledCluster cluster, NodeId leaver) {
        return Set.copyOf(without(cluster, leaver).members());
    }

    /// C-RAB-R1.am2 must-fail (rabia.md §7.6: no model config checks `NonEmptyDecisionCompletes` across a shrink, so the
    /// code carries it): a client op submitted through the engine's submit path while a dead-voter shrink is in flight
    /// completes within [#OP_BOUND_STEPS] pump steps, with no null-decision stall.
    @Test
    void clientOp_submittedWhileADeadVoterShrinkIsInFlight_completesWithinABoundedWait() {
        for (int seed = 0; seed < SEEDS; seed++) {
            var cluster = fiveWithTwoDead(seed);
            var shrink = cluster.engines.get(0).reconfigure(without(cluster, cluster.members.get(3)));
            var command = new TestCommand("during-shrink-" + seed);
            var answer = cluster.engines.get(1).apply(List.of(command));
            var steps = cluster.pumpBounded(() -> answer.isResolved()
                                                  && shrink.isResolved()
                                                  && List.of(0, 1, 2).stream()
                                                         .allMatch(index -> cluster.machines.get(index).getProcessedCommands().contains(command)),
                                            OP_BOUND_STEPS);

            assertThat(steps).as("seed %s: the op and the shrink completed within %s steps", seed, OP_BOUND_STEPS).isNotNegative();
            assertThat(answer.await(timeSpan(3).seconds()).isSuccess()).as("seed %s: the op's caller is answered", seed).isTrue();
            assertThat(shrink.await(timeSpan(3).seconds()).isSuccess()).as("seed %s: the shrink commits", seed).isTrue();
            assertThat(cluster.engines.get(0).voterConfiguration().unwrap().members()).as("seed %s", seed).hasSize(4);
        }
    }

    private static void assertCommits(ScheduledCluster cluster, String id) {
        var command = new TestCommand(id);
        Promise<?> answer = cluster.engines.get(0).apply(List.of(command));

        cluster.pumpUntil(() -> answer.isResolved()
                                && List.of(0, 1, 2).stream().allMatch(index -> cluster.machines.get(index).getProcessedCommands().contains(command)));
        assertThat(answer.await(timeSpan(3).seconds()).isSuccess()).as(id).isTrue();
    }
}
