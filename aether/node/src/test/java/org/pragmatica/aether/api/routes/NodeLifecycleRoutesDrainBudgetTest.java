// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.api.routes;

import java.time.Duration;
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
import org.pragmatica.testing.Pause;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;


/// Covers the disruption-budget guard on `POST /api/nodes/drain/{id}` (13-edge-cases regression).
///
/// Pre-fix the guard computed BOTH sides of the budget inequality from the live SWIM presence set
/// and counted in-flight drains as still-operational. Because a drain does NO lifecycle/KV write and
/// DRAINING is not part of `presentMembers()`, a previously-commanded drain was invisible — the
/// threshold and the post-drain count shrank in lockstep and the guard could never reject sequential
/// in-flight drains, admitting a quorum-losing cascade. The fix thresholds against a stable intended
/// size (configured/peak core count) and subtracts the leader's commanded-but-not-departed drains.
///
/// A second, independent pre-fix defect: the count on both sides was role-blind
/// (`presentMembers()` counts workers alongside cores) — an accidental worker-count floor made of
/// miscounting, since workers carry no consensus weight. The `WorkerBypass` nested class pins the
/// fix: a WORKER drain target bypasses this guard entirely (visibly, via `TransitionResult.message()`),
/// and a CORE target's threshold is computed from `coreCountedMembers()` so a connected worker
/// population never dilutes or inflates it.
class NodeLifecycleRoutesDrainBudgetTest {

    private static final int INTENDED_SIZE = 5;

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
    /// the content-based batch id is irrelevant — an empty encoding satisfies `createBatch`.
    private static org.pragmatica.serialization.Serializer noopSerializer() {
        return new org.pragmatica.serialization.Serializer() {
            @Override
            public <T> void write(io.netty.buffer.ByteBuf byteBuf, T object) {}
        };
    }

    private NodeId node(int index) {
        return new NodeId("node-" + index);
    }

    private NodeId worker(int index) {
        return new NodeId("worker-" + index);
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

    private static MembershipFsm fsmWithWorkers(Set<NodeId> cores, Set<NodeId> workers) {
        var fsm = fsmAllCore(cores);

        workers.forEach(id -> promoteWorker(fsm, id));

        return fsm;
    }

    private static void promoteCore(MembershipFsm fsm, NodeId id) {
        fsm.onSwimHealthy(id, 1L);
        fsm.onMemberDescriptor(labeledInfo(id, Map.of(NodeInfo.LABEL_ROLE, "core")));
    }

    private static void promoteWorker(MembershipFsm fsm, NodeId id) {
        fsm.onSwimHealthy(id, 1L);
        fsm.onMemberDescriptor(labeledInfo(id, Map.of(NodeInfo.LABEL_ROLE, "worker")));
    }

    private static NodeInfo labeledInfo(NodeId id, Map<String, String> labels) {
        return NodeInfo.nodeInfo(id, NodeAddress.nodeAddress("host-x", 6000).unwrap(), labels);
    }

    @Test
    void spotHasNoVoterWeightEvenWhenAuthorityIsUnavailable() {
        var spot = new NodeId("spot-node");
        fsm.onMemberDescriptor(labeledInfo(spot, Map.of(NodeInfo.LABEL_ROLE, "spot")));
        fsm.onSwimHealthy(spot, 1L);
        allPresent = Set.of(spot);
        installedVoters = Set.of();
        assertThat(routes().drainNodeForTest(spot.id()).await().isSuccess()).isTrue();
        assertThat(routes().shutdownNodeForTest(spot.id()).await().isSuccess()).isTrue();
        installedVoters = Set.of(spot);
        assertThat(routes().shutdownNodeForTest(spot.id()).await().isFailure()).isTrue();
    }

    @Test
    void nonVotingCandidatesCannotHideInstalledVoterDeficit() {
        fsm = fsmAllCore(Set.of(node(1), node(2), node(3), node(6), node(7)));
        assertThat(routes().drainNodeForTest(node(1).id()).await().isFailure()).isTrue();
        assertThat(pendingDrains).isEmpty();
    }

    @Test
    void resizedElectorateReplacesBootstrapThreshold() {
        installedVoters = Set.of(node(1), node(2), node(3));
        fsm = fsmAllCore(installedVoters);
        assertThat(routes().drainNodeForTest(node(1).id()).await().isSuccess()).isTrue();
    }

    @Test
    void pendingDepartingVoterIsNotSubtractedTwice() {
        pendingDrains.add(node(1));
        fsm.onDrainRequested(node(1));
        assertThat(fsm.coreCountedMembers()).doesNotContain(node(1));
        assertThat(routes().drainNodeForTest(node(2).id()).await().isSuccess()).isTrue();
    }

    @Test
    void shutdownUsesSameBudgetAndMissingAuthorityFailsClosed() {
        pendingDrains.add(node(1));
        pendingDrains.add(node(2));
        assertThat(routes().shutdownNodeForTest(node(3).id()).await().isFailure()).isTrue();
        pendingDrains.clear();
        installedVoters = Set.of();
        assertThat(routes().shutdownNodeForTest(node(1).id()).await().isFailure()).isTrue();
        assertThat(pendingDrains).isEmpty();
    }

    @Test
    void concurrentOperatorRequestsCannotBothReserveLastSafeDrain() {
        installedVoters = Set.of(node(1), node(2), node(3));
        fsm = fsmAllCore(installedVoters);
        var entered = org.pragmatica.lang.Promise.<org.pragmatica.lang.Unit>promise();
        var release = org.pragmatica.lang.Promise.<org.pragmatica.lang.Unit>promise();
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        var routes = NodeLifecycleRoutes.nodeLifecycleRoutes(this::nodeProxy, target -> {
            calls.incrementAndGet();
            entered.succeed(org.pragmatica.lang.Unit.unit());
            release.await(org.pragmatica.lang.io.TimeSpan.timeSpan(5).seconds());
            pendingDrains.add(target);
        }, () -> Set.copyOf(pendingDrains));
        var first = java.util.concurrent.CompletableFuture.supplyAsync(() -> routes.drainNodeForTest(node(1).id()).await());
        assertThat(entered.await(org.pragmatica.lang.io.TimeSpan.timeSpan(5).seconds()).isSuccess()).isTrue();
        var second = java.util.concurrent.CompletableFuture.supplyAsync(() -> routes.shutdownNodeForTest(node(2).id()).await());
        Pause.pause(Duration.ofMillis(100));
        assertThat(calls).hasValue(1);
        release.succeed(org.pragmatica.lang.Unit.unit());
        assertThat(first.orTimeout(5, java.util.concurrent.TimeUnit.SECONDS).join().isSuccess()).isTrue();
        assertThat(second.orTimeout(5, java.util.concurrent.TimeUnit.SECONDS).join().isFailure()).isTrue();
        assertThat(pendingDrains).containsExactly(node(1));
    }

    @Nested
    class DisruptionBudget {

        @Test
        void drainNode_rejected_whenTwoDrainsAlreadyInFlight() {
            pendingDrains.add(node(1));
            pendingDrains.add(node(2));

            var result = routes().drainNodeForTest(node(3).id())
                                 .onSuccess(_ -> fail("Third drain on a 5-node cluster with two in-flight drains must be rejected"))
                                 .await();

            assertThat(result.isFailure()).isTrue();
            result.onFailure(cause -> assertThat(((HttpError) cause).status()).isEqualTo(HttpStatus.CONFLICT));
            result.onFailure(cause -> assertThat(cause.message()).contains("Disruption budget exceeded"));
        }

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

    /// #<disruption-budget-issue>: workers carry no consensus weight, so the core-minimum guard
    /// scopes to cores only. Fixture: 5 cores (`node-1..5`, matching `DisruptionBudget`'s baseline)
    /// plus 4 workers (`worker-1..4`), all present and READY.
    @Nested
    class WorkerBypass {

        private Set<NodeId> workers;

        @BeforeEach
        void seedWorkers() {
            workers = IntStream.rangeClosed(1, 4)
                               .mapToObj(NodeLifecycleRoutesDrainBudgetTest.this::worker)
                               .collect(Collectors.toCollection(LinkedHashSet::new));
            fsm = fsmWithWorkers(presentMembers(), workers);
            allPresent = new LinkedHashSet<>(presentMembers());
            allPresent.addAll(workers);
        }

        /// The reported repro: on a 5-core + 4-worker cluster, sequentially draining every worker
        /// must never trip the guard — a role-blind guard treats worker headcount as consensus
        /// capacity it doesn't protect, so enough sequential worker drains could wrongly exhaust it.
        @Test
        void drainNode_sequentialWorkerDrains_neverTripTheGuard_onFiveCoreFourWorkerCluster() {
            workers.forEach(target -> {
                var result = routes().drainNodeForTest(target.id())
                                     .onFailure(cause -> fail("Worker " + target.id()
                                                             + " drain must bypass the core-quorum guard entirely: "
                                                             + cause.message()))
                                     .await();

                assertThat(result.isSuccess()).isTrue();
                result.onSuccess(transition -> assertThat(transition.message()).contains("core-guard skipped (role=worker)"));

                pendingDrains.add(target);
            });
        }

        /// Core-side inverse: a connected worker population must not dilute or inflate the CORE
        /// guard's math. Same two-in-flight-core-drains scenario as
        /// `DisruptionBudget.drainNode_rejected_whenTwoDrainsAlreadyInFlight`, now with 4 workers
        /// also present — the guard must still reject at the identical core-scoped threshold.
        @Test
        void drainNode_coreGuard_stillTripsAtCoreScopedThreshold_whenWorkersArePresent() {
            pendingDrains.add(node(1));
            pendingDrains.add(node(2));

            var result = routes().drainNodeForTest(node(3).id())
                                 .onSuccess(_ -> fail("Third core drain on a 5-core+4-worker cluster with two "
                                                     + "in-flight core drains must still be rejected"))
                                 .await();

            assertThat(result.isFailure()).isTrue();
            result.onFailure(cause -> assertThat(((HttpError) cause).status()).isEqualTo(HttpStatus.CONFLICT));
            result.onFailure(cause -> assertThat(cause.message()).contains("Disruption budget exceeded"));
            result.onFailure(cause -> assertThat(cause.message()).contains("core-scoped"));
        }

        /// A pending WORKER drain carries no core-quorum weight and must not deflate the CORE
        /// availability count: with two worker drains pending but zero core drains pending, a core
        /// drain must pass exactly as if nothing were pending (5 - 0 - 1 = 4 >= 3).
        @Test
        void drainNode_coreGuard_ignoresPendingWorkerDrains_whenCheckingCoreBudget() {
            pendingDrains.add(workers.stream().findFirst().orElseThrow());
            pendingDrains.add(workers.stream().skip(1).findFirst().orElseThrow());

            var result = routes().drainNodeForTest(node(1).id())
                                 .onFailure(cause -> fail("A pending WORKER drain must not count against the CORE budget: "
                                                         + cause.message()))
                                 .await();

            assertThat(result.isSuccess()).isTrue();
            result.onSuccess(transition -> assertThat(transition.message()).contains("core-guard applied (role=core"));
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
