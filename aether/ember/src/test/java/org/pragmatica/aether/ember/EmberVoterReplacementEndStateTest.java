// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.ember;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.pragmatica.aether.environment.ComputeProvider;
import org.pragmatica.aether.environment.InstanceId;
import org.pragmatica.aether.environment.InstanceInfo;
import org.pragmatica.aether.environment.InstanceStatus;
import org.pragmatica.aether.environment.InstanceType;
import org.pragmatica.aether.environment.ProviderDefaults;
import org.pragmatica.aether.environment.ProvisionRequest;
import org.pragmatica.aether.node.AetherNode;
import org.pragmatica.aether.node.journal.TransitionJournal;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.testing.PollUntil;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.pragmatica.aether.ember.EmberCluster.emberCluster;
import static org.assertj.core.api.Assertions.assertThat;


/// #2738 on a REAL in-JVM cluster: a voter is declared dead, its replacement is requested, and the reap of the voter is refused
/// while it is still an installed voter, so for a while the cluster is owed one node more than its target. The extra node is
/// transient: the run ends with exactly the target number of voters and the target number of nodes, the provider holds no machine
/// beyond those nodes, and it stays there.
///
/// Three cores, the voter floor: there a dead voter keeps its seat until a replacement is ready (O-1219-R), so holding the
/// replacement's create holds the refusal window open. No reconciler is faked; the provider decorator delays the create, records
/// the terminates, and keeps a machine listed until it is terminated, as a cloud does.
///   - The verdict was true: the voter stays silent, the replacement takes its seat, and the dead node is reaped.
///   - The verdict was false: the voter answers again while its replacement is still being created. Its departure is recorded
///     by then, so it is not taken back: it reads its own departed record and exits (`own-record-departed`), and the
///     replacement takes its seat.
///   - The voter answers again before anything is decided, while the leader only has it `Departing`: it is taken back
///     without any other node having declared it dead, no replacement is requested and no machine is added.
@PortBudget
class EmberVoterReplacementEndStateTest {
    private static final int SIZE = 3;
    private static final int MGMT_OFFSET = 40;
    private static final int APP_HTTP_OFFSET = 80;

    private static final EmberTestPorts.Block PORTS = new EmberTestPorts.Block(EmberTestPorts.POOL_FIRST,
                                                                               EmberTestPorts.POOL_LAST,
                                                                               EmberTestPorts.POOL_STEP,
                                                                               2 * SIZE + 6,
                                                                               MGMT_OFFSET,
                                                                               APP_HTTP_OFFSET);

    private static final TimeSpan START_BOUND = TimeSpan.timeSpan(120).seconds();
    private static final TimeSpan STOP_BOUND = TimeSpan.timeSpan(60).seconds();
    private static final TimeSpan RECONCILE_INTERVAL = TimeSpan.timeSpan(5).seconds();
    private static final Duration POLL = Duration.ofMillis(100);
    private static final Duration VERDICT_BOUND = Duration.ofSeconds(120);
    /// Long enough for the reap of the dead voter to be attempted, and refused, more than once.
    private static final Duration REFUSAL_WINDOW = Duration.ofSeconds(20);
    private static final Duration EXIT_BOUND = Duration.ofSeconds(60);
    private static final Duration RETURN_BOUND = Duration.ofSeconds(60);
    private static final Duration SETTLE_BOUND = Duration.ofSeconds(240);
    /// Nine reconcile rounds at [#RECONCILE_INTERVAL].
    private static final Duration STABLE_WINDOW = Duration.ofSeconds(45);

    private final Promise<Unit> createGate = Promise.promise();
    private final AtomicInteger createsRequested = new AtomicInteger();
    private final Queue<String> created = new ConcurrentLinkedQueue<>();
    private final Queue<String> reapedWhileVoter = new ConcurrentLinkedQueue<>();
    /// Seed and created machines that nobody has terminated, whether or not their node still runs.
    private final Set<String> machines = ConcurrentHashMap.newKeySet();
    private EmberCluster cluster;

    @AfterEach
    void tearDown() {
        createGate.succeed(Unit.unit());
        if (cluster != null) {
            cluster.stop().await(STOP_BOUND);
        }
    }

    @Test
    @Timeout(900)
    void deadVoter_reapRefusedWhileItsReplacementIsProvisioned_endsAtTargetVotersAndNodes() {
        start("vra");
        var victim = declareAVoterDead();

        assertSeatKeptAndNotReaped(victim, REFUSAL_WINDOW);
        releaseTheReplacement();
        assertSettlesAtTarget();
        assertVoterReplaced(victim);
    }

    @Test
    @Timeout(900)
    void voterThatReturnsAfterItWasDeclaredDead_isRefusedAndExits_endsAtTargetVotersAndNodes() {
        start("vrb");
        var victim = declareAVoterDead();

        assertThat(nodeIds()).as("the voter still runs when it returns").contains(victim.self());
        victim.blackhole(false);
        // The create is still held, so no replacement pushes the voter out: it leaves on its own departed record.
        PollUntil.pollUntil(() -> cluster.exitCodeOf(victim.self().id()),
                            Option::isPresent,
                            EXIT_BOUND,
                            POLL)
                 .assertMet("the returned voter exits; " + picture());
        assertThat(cluster.exitCodeOf(victim.self().id())).as("refused, not drained")
                  .isEqualTo(Option.some(AetherNode.EXIT_IDENTITY_REFUSED));
        releaseTheReplacement();
        assertSettlesAtTarget();
        assertVoterReplaced(victim);
    }

    @Test
    @Timeout(900)
    void voterThatReturnsBeforeItsDepartureIsDecided_isTakenBack_andNoReplacementIsRequested() {
        start("vrc");
        var victim = silenceAVoter();
        var leader = leaderOtherThan(victim);

        PollUntil.pollUntil(() -> stateOn(leader, victim), "Departing"::equals, VERDICT_BOUND, POLL).assertMet("the leader has the silent voter as departing");
        victim.blackhole(false);
        PollUntil.pollUntil(() -> takenBack(victim), Boolean::booleanValue, RETURN_BOUND, POLL).assertMet("the voter is taken back; " + seenByTheLeader(victim));
        // Longer than the silent voter would have needed to be declared dead. A suspicion another node raised before the
        // return may still reach the leader by gossip; it can be refuted, so it is not a loss.
        var lost = PollUntil.pollUntil(() -> standingOf(victim),
                                       standing -> !standing.keepsItsSeat(),
                                       STABLE_WINDOW,
                                       POLL);

        assertThat(lost.met()).as("the voter stays; %s", lost.describe("losing it")).isFalse();
        PollUntil.pollUntil(() -> takenBack(victim), Boolean::booleanValue, RETURN_BOUND, POLL).assertMet("the voter ends as a member; " + seenByTheLeader(victim));
        // The end state alone cannot tell a voter taken back from one declared dead and then let in again.
        assertThat(statesEntered(leader, victim)).as("the leader's journal of the fault").contains("Departing");
        assertThat(cluster.allNodes()).filteredOn(node -> !node.self()
                                                               .equals(victim.self()))
                  .allSatisfy(node -> assertThat(statesEntered(node, victim)).doesNotContain("Dead"));
    }

    private String seenByTheLeader(AetherNode victim) {
        return stateOn(leaderOtherThan(victim), victim) + "; " + picture();
    }

    private void start(String prefix) {
        cluster = EmberTestPorts.startedCluster(PORTS, basePort -> gatedCluster(basePort, prefix), START_BOUND);
        PollUntil.pollUntil(this::settledAtTarget, Boolean::booleanValue, VERDICT_BOUND, POLL).assertMet("three cores, all voters, before the fault");
        nodeIds().forEach(node -> machines.add(node.id()));
    }

    private EmberCluster gatedCluster(int basePort, String prefix) {
        var built = emberCluster(SIZE, basePort, basePort + MGMT_OFFSET, basePort + APP_HTTP_OFFSET, prefix);

        built.withReconciliationIntervalForNewNodes(RECONCILE_INTERVAL);
        built.withComputeProviderDecorator(GatedProvider::new);

        return built;
    }

    private AetherNode silenceAVoter() {
        var followers = cluster.allNodes().stream().filter(node -> !node.isLeader()).toList();

        assertThat(followers).isNotEmpty();
        var victim = followers.getFirst();

        assertThat(createsRequested).as("no replacement is asked for before the fault").hasValue(0);
        victim.blackhole(true);

        return victim;
    }

    /// Silences a non-leader voter until the leader holds it Dead and has asked the provider for its replacement.
    private AetherNode declareAVoterDead() {
        var victim = silenceAVoter();

        PollUntil.pollUntil(() -> stateOn(leaderOtherThan(victim),
                                          victim) + "/" + createsRequested.get(),
                            seen -> seen.startsWith("Dead/") && !seen.endsWith("/0"),
                            VERDICT_BOUND,
                            POLL)
                 .assertMet("the leader holds the voter Dead and asks for a replacement");
        assertThat(votersOn(leaderOtherThan(victim))).as("the dead voter is still installed when its replacement is asked for")
                  .contains(victim.self());

        return victim;
    }

    private void assertSeatKeptAndNotReaped(AetherNode victim, Duration window) {
        var broken = PollUntil.pollUntil(() -> votersOn(leaderOtherThan(victim)).contains(victim.self()) && nodeIds().contains(victim.self()),
                                         held -> !held,
                                         window,
                                         POLL);

        assertThat(broken.met()).as("the dead voter keeps its seat and its node until a replacement is ready; %s",
                                    broken.describe("a break"))
                  .isFalse();
    }

    /// The target holds until the replacement boots, so the end state is read only after the provider has really created it.
    private void releaseTheReplacement() {
        createGate.succeed(Unit.unit());
        PollUntil.pollUntil(created::size, count -> count > 0, VERDICT_BOUND, POLL).assertMet("the provider creates the replacement");
    }

    private void assertSettlesAtTarget() {
        PollUntil.pollUntil(this::settledAtTarget, Boolean::booleanValue, SETTLE_BOUND, POLL).assertMet("target voters and target nodes; " + picture());
        PollUntil.pollUntil(this::machinesMatchNodes, Boolean::booleanValue, SETTLE_BOUND, POLL).assertMet("every machine that left the cluster is terminated; machines held: " + machines
                                                                                                          + "; " + picture());
        var left = PollUntil.pollUntil(this::settledAtTarget, settled -> !settled, STABLE_WINDOW, POLL);

        assertThat(left.met()).as("the end state holds over further reconcile rounds; %s; %s",
                                  left.describe("a departure from it"),
                                  picture())
                  .isFalse();
        assertThat(reapedWhileVoter).as("a node was terminated while it was an installed voter").isEmpty();
    }

    /// The leader has the voter as a member, the cluster is at its target and nothing was asked of the provider.
    private boolean takenBack(AetherNode victim) {
        return "Member".equals(stateOn(leaderOtherThan(victim), victim)) && nothingChanged();
    }

    /// No replacement was asked for, and the voter sets, the core members and the machines are still the target ones.
    private boolean nothingChanged() {
        return createsRequested.get() == 0
               && settledAtTarget()
               && machinesMatchNodes();
    }

    private Standing standingOf(AetherNode victim) {
        var state = stateOn(leaderOtherThan(victim), victim);

        return Standing.standing(state, nothingChanged(), picture());
    }

    /// One sample of a returned voter as the leader sees it.
    private record Standing(String stateOnLeader, boolean nothingChanged, String picture) {
        private static final Set<String> SEATED_STATES = Set.of("Member", "Suspect");

        static Standing standing(String stateOnLeader, boolean nothingChanged, String picture) {
            return new Standing(stateOnLeader, nothingChanged, picture);
        }

        boolean keepsItsSeat() {
            return SEATED_STATES.contains(stateOnLeader) && nothingChanged;
        }
    }

    /// The states `observer`'s membership view has moved `subject` into, from its transition journal.
    private static List<String> statesEntered(AetherNode observer, AetherNode subject) {
        return observer.transitionJournal()
                       .snapshot(TransitionJournal.Layer.FSM, Integer.MAX_VALUE)
                       .stream()
                       .filter(entry -> subject.self()
                                               .id()
                                               .equals(entry.nodeId()))
                       .map(TransitionJournal.Entry::to)
                       .toList();
    }

    private void assertVoterReplaced(AetherNode victim) {
        var voters = votersOn(leaderOtherThan(victim));

        assertThat(nodeIds()).as("the replaced voter's node is gone").doesNotContain(victim.self());
        assertThat(voters).as("the replaced voter holds no seat").doesNotContain(victim.self());
        assertThat(voters.stream().map(NodeId::id)).as("the replacement %s holds a seat", created)
                  .containsAnyElementsOf(created);
    }

    /// The provider's nodes, the voters every node installs and the core members the leader counts are one and the same set of [#SIZE].
    private boolean settledAtTarget() {
        var nodes = nodeIds();

        return nodes.size() == SIZE
               && cluster.allNodes()
                         .stream()
                         .allMatch(node -> votersOn(node).equals(nodes))
               && cluster.allNodes()
                         .stream()
                         .filter(AetherNode::isLeader)
                         .anyMatch(leader -> leader.membershipFsm()
                                                   .coreMembers()
                                                   .equals(nodes));
    }

    private boolean machinesMatchNodes() {
        return machines.equals(nodeIds().stream().map(NodeId::id).collect(Collectors.toSet()));
    }

    private String picture() {
        Map<String, Set<NodeId>> voters = cluster.allNodes()
                                                 .stream()
                                                 .collect(Collectors.toMap(node -> node.self()
                                                                                       .id(),
                                                                           EmberVoterReplacementEndStateTest::votersOn));

        return "installed voters by node: " + voters
             + "; creates requested: " + createsRequested.get()
             + "; created: " + created;
    }

    private Set<NodeId> nodeIds() {
        return cluster.allNodes()
                      .stream()
                      .map(AetherNode::self)
                      .collect(Collectors.toUnmodifiableSet());
    }

    /// The silenced node may still believe it leads nothing or everything, so it is never the one asked.
    private AetherNode leaderOtherThan(AetherNode victim) {
        var others = cluster.allNodes().stream().filter(node -> node != victim).toList();

        return others.stream()
                     .filter(AetherNode::isLeader)
                     .findFirst()
                     .orElse(others.getFirst());
    }

    private static String stateOn(AetherNode observer, AetherNode subject) {
        return String.valueOf(observer.membershipFsm().memberStates().get(subject.self()));
    }

    private static Set<NodeId> votersOn(AetherNode node) {
        return EmberNodeReplacementTest.installedVoters(node);
    }

    /// The Ember provider with its creates held at [#createGate] and every terminate of an installed voter recorded. It lists
    /// [#machines] as a cloud would: the Ember provider lists its seeds without a node-id label and forgets a node that stopped
    /// itself, so a reap would find no instance to terminate.
    private final class GatedProvider implements ComputeProvider {
        private final ComputeProvider delegate;

        private GatedProvider(ComputeProvider delegate) {
            this.delegate = delegate;
        }

        @Override
        public ProviderDefaults providerDefaults() {
            return delegate.providerDefaults();
        }

        @Override
        public Promise<InstanceInfo> createFrom(ProvisionRequest request) {
            createsRequested.incrementAndGet();

            return createGate.flatMap(_ -> delegate.createFrom(request))
                             .onSuccess(instance -> created.add(instance.id().value()))
                             .onSuccess(instance -> machines.add(instance.id().value()));
        }

        @Override
        public Promise<Unit> terminate(InstanceId instanceId) {
            cluster.allNodes()
                   .stream()
                   .filter(AetherNode::isLeader)
                   .filter(leader -> votersOn(leader).stream()
                                             .anyMatch(voter -> voter.id()
                                                                     .equals(instanceId.value())))
                   .forEach(leader -> reapedWhileVoter.add(instanceId.value() + " on " + leader.self().id()));

            return delegate.terminate(instanceId)
                           .onSuccess(_ -> machines.remove(instanceId.value()));
        }

        @Override
        public Promise<List<InstanceInfo>> listInstances() {
            return delegate.listInstances()
                           .map(this::asCloudListing);
        }

        @Override
        public Promise<InstanceInfo> instanceStatus(InstanceId instanceId) {
            return machines.contains(instanceId.value())
                   ? listInstances().map(listed -> machine(listed, instanceId.value()))
                   : delegate.instanceStatus(instanceId);
        }

        private List<InstanceInfo> asCloudListing(List<InstanceInfo> listed) {
            var others = listed.stream().filter(instance -> !machines.contains(instance.id().value()));

            return Stream.concat(others,
                                 machines.stream().map(id -> machine(listed, id)))
                         .toList();
        }

        private InstanceInfo machine(List<InstanceInfo> listed, String id) {
            return listed.stream()
                         .filter(instance -> instance.id()
                                                     .value()
                                                     .equals(id) && !instance.tags()
                                                                             .isEmpty())
                         .findFirst()
                         .orElseGet(() -> labelledMachine(id));
        }

        private InstanceInfo labelledMachine(String id) {
            return new InstanceInfo(new InstanceId(id),
                                    InstanceStatus.RUNNING,
                                    List.of(),
                                    InstanceType.ON_DEMAND,
                                    Map.of("aether.node-id", id),
                                    Option.some(id),
                                    Option.none());
        }
    }
}
