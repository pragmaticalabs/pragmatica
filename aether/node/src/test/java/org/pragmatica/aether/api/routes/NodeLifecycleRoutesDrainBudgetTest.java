// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.api.routes;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.pragmatica.aether.deployment.membership.fsm.MembershipFsm;
import org.pragmatica.aether.management.route.LeaderRefusal;
import org.pragmatica.aether.deployment.membership.view.MembershipView;
import org.pragmatica.aether.metrics.ClusterSyncCollector;
import org.pragmatica.aether.metrics.NodeReportedState;
import org.pragmatica.aether.node.ManageableNode;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.NodeInfo;
import org.pragmatica.http.HttpError;
import org.pragmatica.http.HttpStatus;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.net.tcp.NodeAddress;

import java.lang.reflect.Proxy;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;


/// The route's side of the disruption budget on `POST /api/nodes/drain/{id}` (13-edge-cases regression).
///
/// #3413 P11a B5 moved the judgment: the budget, the role rule (a worker or spot target bypasses the core budget) and the empty-electorate
/// refusal are the ledger's admission, so this class no longer pins them. Their pins, each with its control:
/// `DrainLedgerTransitionsTest` (`accept_ofACoreTarget_whoseBudgetDoesNotHold_isRefused_andWhenItHoldsIsAccepted`,
/// `accept_ofACoreTarget_doesNotCountItsOwnVoterNorACountedNonVoter`, `accept_ofACoreTarget_withNoInstalledVoters_isRefused_andWithThemIsAccepted`,
/// `accept_ofAWorker_skipsTheBudget`, `accept_ofACoreTarget_isNotDeflatedByAQueuedWorker`,
/// `accept_ofSequentialWorkers_neverTripsTheBudget_onFiveCoresAndFourWorkers`), `DrainRosterRoleTest` (the role rule),
/// `LedgerIssuerRedsTest#budgetRace_twoConcurrentAccepts_exactlyOneCommits` (two concurrent requests, one reserves the last safe drain) and
/// `NodeLifecycleRoutesDrainRefusalTest#drainRefusal_budgetNotHeld_namesTheDisruptionBudget` (the 409 and its text).
/// What stays here is what the route does around the port: the leader refusals ([LeaderDrain]) and the hand-off to the port.
class NodeLifecycleRoutesDrainBudgetTest {

    private static final int INTENDED_SIZE = 5;
    private static final TimeSpan BOUND = TimeSpan.timeSpan(30).seconds();

    private final Set<NodeId> pendingDrains = new LinkedHashSet<>();
    private final List<String> routedEvents = new CopyOnWriteArrayList<>();

    private KVStore<AetherKey, AetherValue> kvStore;
    private MembershipFsm fsm;
    private Set<NodeId> allPresent;
    private Set<NodeId> installedVoters;
    private Option<NodeId> currentLeader = Option.none();
    private NodeId handlingNode = new NodeId("handler-self");

    @BeforeEach
    void setUp() {
        var router = MessageRouter.DelegateRouter.delegate();
        router.quiesce();
        kvStore = new KVStore<>(router, noopSerializer(), null);
        fsm = fsmAllCore(presentMembers());
        allPresent = presentMembers();
        installedVoters = presentMembers();
    }

    /// No-op serializer: this test seeds the KV store directly (not via consensus dedup), so
    /// the batch id is irrelevant — an empty encoding satisfies `createBatch`.
    private static org.pragmatica.serialization.Serializer noopSerializer() {
        return new org.pragmatica.serialization.Serializer() {
            @Override
            public <T> void write(io.netty.buffer.ByteBuf byteBuf, T object) {}
        };
    }

    private NodeId node(int index) {
        return new NodeId("node-" + index);
    }

    private Set<NodeId> presentMembers() {
        return IntStream.rangeClosed(1, INTENDED_SIZE)
                        .mapToObj(this::node)
                        .collect(Collectors.toCollection(LinkedHashSet::new));
    }

    private NodeLifecycleRoutes routes() {
        return NodeLifecycleRoutes.nodeLifecycleRoutes(this::nodeProxy,
                                                       pendingDrains::add,
                                                       () -> Set.copyOf(pendingDrains));
    }

    private MembershipView membershipView() {
        var snapshot = new LinkedHashMap<NodeId, MembershipView.MemberView>();
        allPresent.forEach(peer -> snapshot.put(peer, new MembershipView.MemberView(peer, null)));

        return new MembershipView() {
            @Override
            public Map<NodeId, MemberView> snapshot() {
                return Map.copyOf(snapshot);
            }

            @Override
            public Option<MemberView> get(NodeId peer) {
                return Option.option(snapshot.get(peer));
            }
        };
    }

    /// All present members report READY so an admitted drain flows through the READY gate and
    /// succeeds — proving the budget guard did NOT reject (rather than being masked by a later guard).
    private ClusterSyncCollector metricsCollector() {
        var states = allPresent.stream()
                               .collect(Collectors.toMap(peer -> peer, _ -> NodeReportedState.READY));
        return (ClusterSyncCollector) Proxy.newProxyInstance(
            ClusterSyncCollector.class.getClassLoader(),
            new Class[]{ClusterSyncCollector.class},
            (_, method, _) -> switch (method.getName()) {
                case "reportedStates" -> Map.copyOf(states);
                case "hasAuthoritativeReadiness" -> Boolean.TRUE;
                default -> throw new UnsupportedOperationException("Not implemented: " + method.getName());
            });
    }

    private ManageableNode nodeProxy() {
        return (ManageableNode) Proxy.newProxyInstance(
            ManageableNode.class.getClassLoader(),
            new Class[]{ManageableNode.class},
            (_, method, args) -> switch (method.getName()) {
                case "membershipView" -> membershipView();
                case "metricsCollector" -> metricsCollector();
                case "coreNodeIds" -> installedVoters;
                case "initialTopology" -> presentMembers().stream().toList();
                case "membershipFsm" -> fsm;
                case "kvStore" -> kvStore;
                case "leader" -> currentLeader;
                case "self" -> handlingNode;
                case "route" -> recordRoute(args);
                default -> throw new UnsupportedOperationException("Not implemented in test proxy: " + method.getName());
            });
    }

    private Object recordRoute(Object[] args) {
        routedEvents.add(String.valueOf(args[0]));
        return null;
    }

    private static MembershipFsm fsmAllCore(Set<NodeId> ids) {
        var fsm = MembershipFsm.membershipFsm();

        ids.forEach(id -> promoteCore(fsm, id));

        return fsm;
    }

    private static void promoteCore(MembershipFsm fsm, NodeId id) {
        fsm.onSwimHealthy(id, 1L);
        fsm.onMemberDescriptor(labeledInfo(id, Map.of(NodeInfo.LABEL_ROLE, "core")));
    }

    private static NodeInfo labeledInfo(NodeId id, Map<String, String> labels) {
        return NodeInfo.nodeInfo(id, NodeAddress.nodeAddress("host-x", 6000).unwrap(), labels);
    }

    @Test
    void resizedElectorateReplacesBootstrapThreshold() {
        installedVoters = Set.of(node(1), node(2), node(3));
        fsm = fsmAllCore(installedVoters);
        assertThat(routes().drainNodeForTest(node(1).id()).await().isSuccess()).isTrue();
    }

    /// The admitted answer names where the decision was made: the drain ledger's one admission (#3413 P11a B5), for a drain and for a shutdown.
    /// Red when: the note is dropped or reworded to something that no longer names the ledger's budget and floor.
    @Test
    void admittedAnswer_namesTheLedgersAdmission_forDrainAndShutdown() {
        var note = "admitted by the drain ledger: disruption budget and slice floor held";

        assertThat(routes().drainNodeForTest(node(1).id()).await(BOUND).unwrap().message()).as("drain").contains(note);
        assertThat(routes().shutdownNodeForTest(node(2).id()).await(BOUND).unwrap().message()).as("shutdown").contains(note);
    }

    @Test
    void pendingDepartingVoterIsNotSubtractedTwice() {
        pendingDrains.add(node(1));
        fsm.onDrainRequested(node(1));
        assertThat(fsm.coreCountedMembers()).doesNotContain(node(1));
        assertThat(routes().drainNodeForTest(node(2).id()).await().isSuccess()).isTrue();
    }

    /// #1055: a commanded drain is the operator's decision, so the surplus-drain gate does not reach it: another core is suspected and the
    /// request still goes to the port. The node proxy offers no reconciler, so a route that asked for replacements in flight would fail here too.
    @Test
    void drainAndShutdown_anotherCoreSuspected_stillReachThePort() {
        fsm.onSwimSuspect(node(3), 2L);
        assertThat(fsm.healthHints()).as("control: a counted core is suspected").containsKey(node(3));

        assertThat(routes().drainNodeForTest(node(1).id()).await(BOUND).isSuccess()).as("drain").isTrue();
        assertThat(routes().shutdownNodeForTest(node(2).id()).await(BOUND).isSuccess()).as("shutdown").isTrue();
        assertThat(pendingDrains).containsExactly(node(1), node(2));
    }

    @Nested
    class DisruptionBudget {

        /// #3413 P11a B5: the budget is the ledger writer's (Input.Accept carries it), not the route's. With two drains pending a third
        /// would breach it, and the route still hands the request to the port: the answer is the port's. Pre-B5 the route refused it itself.
        @Test
        void drainNode_budgetBreach_isNotPreCheckedByTheRoute_thePortAnswers() {
            pendingDrains.add(node(1));
            pendingDrains.add(node(2));

            var result = routes().drainNodeForTest(node(3).id()).await();

            assertThat(pendingDrains).as("the request reached the port").contains(node(3));
            assertThat(result.isSuccess()).as("the port's answer is the route's").isTrue();
        }

        @Test
        void drainNode_allowed_whenNoDrainsInFlight() {
            var result = routes().drainNodeForTest(node(1).id())
                                 .onFailure(cause -> fail("First drain on a healthy 5-node cluster must pass the budget: " + cause.message()))
                                 .await();

            assertThat(result.isSuccess()).isTrue();
            result.onSuccess(transition -> assertThat(transition.state()).isEqualTo(NodeReportedState.DRAINING.name()));
        }

        @Test
        void drainNode_allowed_whenOneDrainInFlight() {
            pendingDrains.add(node(1));

            var result = routes().drainNodeForTest(node(2).id())
                                 .onFailure(cause -> fail("Second drain (one in flight) must still pass the budget on a 5-node cluster: " + cause.message()))
                                 .await();

            assertThat(result.isSuccess()).isTrue();
        }

        @Test
        void drainNode_chargesTargetOnce_whenAlreadyPending() {
            // Target already registered (retried call): it must be charged exactly once, not twice.
            // With one OTHER drain in flight + this target pending, available = 5 - 1 - 1 = 3 >= 3 → allowed.
            pendingDrains.add(node(1));
            pendingDrains.add(node(2));

            var result = routes().drainNodeForTest(node(2).id())
                                 .onFailure(cause -> fail("Re-drain of an already-pending target must not be double-counted: " + cause.message()))
                                 .await();

            assertThat(result.isSuccess()).isTrue();
        }
    }

    /// #3348: an operator drain of the current leader is a typed 409 decided before the readiness lookup and before
    /// anything is dispatched; the leader has no row in the readiness view, so without it the answer is the 404.
    @Nested
    class LeaderDrain {
        @Test
        void leaderTarget_refusedWithTypedConflictAndNothingDispatched() {
            currentLeader = Option.some(node(1));
            allPresent = Set.of(node(2), node(3), node(4), node(5));

            var failure = routes().drainNodeForTest(node(1).id()).await();

            assertThat(failure.isFailure()).isTrue();
            failure.onFailure(cause -> {
                assertThat(cause).isInstanceOf(NodeLifecycleRoutes.LeaderCannotBeDrained.class);
                assertThat(((NodeLifecycleRoutes.LeaderCannotBeDrained) cause).httpStatus()).isEqualTo(HttpStatus.CONFLICT);
                assertThat(cause.message()).as("the CLI recognises this refusal by the shared wording").contains(LeaderRefusal.DRAIN_REASON);
                assertThat(cause.message()).isEqualTo(
                    "Cannot drain node node-1: it is the current leader or the node handling this request, and such a node is not drained. Move leadership first:"
                    + " stop this node's process from outside the cluster (the service manager or the container runtime) so the cluster elects another"
                    + " leader, then drain this node once it is no longer the leader. `aether nodes shutdown` is refused for the leader too.");
            });
            assertThat(pendingDrains).isEmpty();
        }

        @Test
        void leaderTargetRefusedEvenWhenViewReportsItReady() {
            currentLeader = Option.some(node(1));

            var failure = routes().drainNodeForTest(node(1).id()).await();

            failure.onSuccess(_ -> fail("the leader must not be admitted"))
                   .onFailure(cause -> assertThat(cause).isInstanceOf(NodeLifecycleRoutes.LeaderCannotBeDrained.class));
            assertThat(pendingDrains).isEmpty();
        }

        @Test
        void nonLeaderTargetUnknownToTheView_stillLifecycleNotFound() {
            currentLeader = Option.some(node(1));
            allPresent = Set.of(node(1), node(2), node(3), node(4));

            var answer = routes().drainNodeForTest(node(5).id()).await();

            answer.onSuccess(_ -> fail("a target with no reported state must not be admitted"))
                  .onFailure(cause -> {
                      assertThat(cause).isInstanceOf(HttpError.class);
                      assertThat(((HttpError) cause).status()).isEqualTo(HttpStatus.NOT_FOUND);
                      assertThat(cause.message()).contains("Node lifecycle not found");
                  });
            assertThat(pendingDrains).isEmpty();
        }

        @Test
        void noLeaderKnown_targetUnknownToTheView_keepsLifecycleNotFound() {
            currentLeader = Option.none();
            allPresent = Set.of(node(2), node(3), node(4), node(5));

            routes().drainNodeForTest(node(1).id()).await()
                    .onSuccess(_ -> fail("a target with no reported state must not be admitted"))
                    .onFailure(cause -> assertThat(cause.message()).contains("Node lifecycle not found"));
            assertThat(pendingDrains).isEmpty();
        }

        @Test
        void followerTargetReady_isAdmitted() {
            currentLeader = Option.some(node(1));

            assertThat(routes().drainNodeForTest(node(2).id()).await().isSuccess()).isTrue();
            assertThat(pendingDrains).containsExactly(node(2));
        }

        /// #3348 (R-a): the handler runs on the believed leader, so a target equal to the handling node is refused
        /// whether or not this node has learned of its own election; the arm with no leader known pins "own id compared".
        @Test
        void selfTarget_noLeaderKnown_isRefused() {
            currentLeader = Option.none();
            handlingNode = node(3);

            assertRefusedAndNothingDispatched(node(3));
        }

        @Test
        void selfTarget_whileLeaderStateStillNamesTheOldLeader_isRefused() {
            currentLeader = Option.some(node(1));
            handlingNode = node(3);

            assertRefusedAndNothingDispatched(node(3));
        }

        @Test
        void otherNodeThatIsTheLeader_isRefused() {
            currentLeader = Option.some(node(1));
            handlingNode = node(3);

            assertRefusedAndNothingDispatched(node(1));
        }

        @Test
        void readyFollowerHandledOnTheLeader_isAdmitted() {
            currentLeader = Option.some(node(1));
            handlingNode = node(1);

            assertThat(routes().drainNodeForTest(node(2).id()).await().isSuccess()).isTrue();
            assertThat(pendingDrains).containsExactly(node(2));
        }

        private void assertRefusedAndNothingDispatched(NodeId target) {
            routes().drainNodeForTest(target.id()).await()
                    .onSuccess(_ -> fail("a drain of the leader or of the handling node must not be admitted"))
                    .onFailure(cause -> assertThat(cause).isInstanceOf(NodeLifecycleRoutes.LeaderCannotBeDrained.class));
            assertThat(pendingDrains).isEmpty();
        }

        /// #3348 (R-b, R-c): an API shutdown of the leader, or of the handling node, is refused with its own typed text
        /// and nothing is dispatched; a shutdown of a follower handled on the leader is still admitted (control).
        @Test
        void shutdownOfTheLeader_isRefusedWithItsOwnTextAndNothingDispatched() {
            currentLeader = Option.some(node(1));
            handlingNode = node(1);

            routes().shutdownNodeForTest(node(1).id()).await()
                    .onSuccess(_ -> fail("a shutdown of the leader must not be admitted"))
                    .onFailure(cause -> {
                        assertThat(cause).isInstanceOf(NodeLifecycleRoutes.LeaderCannotBeShutDown.class);
                        assertThat(((NodeLifecycleRoutes.LeaderCannotBeShutDown) cause).httpStatus()).isEqualTo(HttpStatus.CONFLICT);
                        assertThat(cause.message()).as("the CLI recognises this refusal by the shared wording").contains(LeaderRefusal.SHUTDOWN_REASON);
                        assertThat(cause.message()).startsWith("Cannot shut down node node-1: it is the current leader")
                                                   .contains("the service manager or the container runtime");
                    });
            assertThat(pendingDrains).isEmpty();
        }

        @Test
        void shutdownOfTheHandlingNode_whileLeaderStateNamesAnother_isRefused() {
            currentLeader = Option.some(node(1));
            handlingNode = node(3);

            routes().shutdownNodeForTest(node(3).id()).await()
                    .onSuccess(_ -> fail("a shutdown of the handling node must not be admitted"))
                    .onFailure(cause -> assertThat(cause).isInstanceOf(NodeLifecycleRoutes.LeaderCannotBeShutDown.class));
            assertThat(pendingDrains).isEmpty();
        }

        @Test
        void shutdownOfAFollowerHandledOnTheLeader_isAdmitted() {
            currentLeader = Option.some(node(1));
            handlingNode = node(1);

            assertThat(routes().shutdownNodeForTest(node(2).id()).await().isSuccess()).isTrue();
            assertThat(pendingDrains).containsExactly(node(2));
        }

        @Test
        void drainRefusalNamesOnlySafeExits_andRefusesShutdownToo() {
            currentLeader = Option.some(node(1));

            routes().drainNodeForTest(node(1).id()).await()
                    .onFailure(cause -> assertThat(cause.message()).contains("the service manager or the container runtime")
                                                                     .contains("`aether nodes shutdown` is refused for the leader too"));
        }
    }
}
