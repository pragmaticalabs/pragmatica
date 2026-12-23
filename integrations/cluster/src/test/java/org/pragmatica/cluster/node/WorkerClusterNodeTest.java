// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.cluster.node;

import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;
import java.util.stream.Stream;

import org.pragmatica.cluster.node.forward.ForwardApplyRequest;
import org.pragmatica.cluster.node.forward.ForwardApplyResponse;
import org.pragmatica.cluster.node.rabia.RabiaNode;
import org.pragmatica.cluster.state.kvstore.IncarnationTag;
import org.pragmatica.consensus.Command;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.leader.LeaderManager;
import org.pragmatica.consensus.net.ClusterNetwork;
import org.pragmatica.consensus.net.NetworkMessage;
import org.pragmatica.consensus.net.NetworkServiceMessage;
import org.pragmatica.consensus.net.NodeInfo;
import org.pragmatica.consensus.net.WriteOutcome;
import org.pragmatica.consensus.rabia.RabiaEngine;
import org.pragmatica.consensus.rabia.RabiaProtocolMessage;
import org.pragmatica.consensus.rabia.ReconfigurationError;
import org.pragmatica.consensus.rabia.ClusterConfig;
import org.pragmatica.consensus.rabia.CorrelationId;
import org.pragmatica.consensus.rabia.VoterConfiguration;
import org.pragmatica.consensus.topology.ClusterStateNotification;
import org.pragmatica.consensus.topology.GenerationSnapshotSource;
import org.pragmatica.consensus.topology.TopologyConfig;
import org.pragmatica.consensus.topology.TopologyManager;
import org.pragmatica.consensus.topology.TransportObservation;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.messaging.MessageRouter.DelegateRouter;
import org.pragmatica.messaging.MessageRouter.Entry;
import org.pragmatica.net.tcp.NodeAddress;
import org.pragmatica.net.tcp.TlsConfig;
import org.pragmatica.net.tcp.security.SelfSignedCertificateProvider;
import org.pragmatica.serialization.Deserializer;
import org.pragmatica.serialization.Serializer;
import org.pragmatica.testlogging.LogCapture;

import org.apache.logging.log4j.Level;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;

import static org.pragmatica.lang.io.TimeSpan.timeSpan;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;


/// C-RHA2-L2: a worker's node without a consensus engine. The first four groups run over a mocked transport, the last over the production
/// assembly, never started.
class WorkerClusterNodeTest {
    private static final NodeId SELF = new NodeId("worker-1");
    private static final NodeId CORE_1 = new NodeId("core-1");
    private static final NodeId CORE_2 = new NodeId("core-2");
    private static final NodeId CORE_3 = new NodeId("core-3");
    /// The election state is package-private; its logger is named by its class.
    private static final String ELECTION_LOGGER = "org.pragmatica.consensus.leader.fsm.LeaderElectionState";

    private record Cmd(String name) implements Command {}

    private final TopologyManager topologyManager = mock(TopologyManager.class);
    private final ClusterNetwork network = mock(ClusterNetwork.class);
    private final LeaderManager leaderManager = mock(LeaderManager.class);
    private final List<NodeId> targets = new CopyOnWriteArrayList<>();
    private final List<ForwardApplyRequest<?>> sent = new CopyOnWriteArrayList<>();
    private WorkerClusterNode<Cmd> node;

    @BeforeEach
    void setUp() {
        when(topologyManager.self()).thenReturn(info(SELF, 4800, Map.of()));
        when(topologyManager.start()).thenReturn(Promise.unitPromise());
        when(topologyManager.stop()).thenReturn(Promise.unitPromise());
        when(network.start()).thenReturn(Promise.unitPromise());
        when(network.stop()).thenReturn(Promise.unitPromise());
        when(network.send(any(), any(), any())).thenAnswer(call -> {
            targets.add(call.getArgument(0));
            sent.add(call.getArgument(1));

            return Promise.success(new WriteOutcome.Sent(call.getArgument(0)));
        });
        node = WorkerClusterNode.workerClusterNode(topologyManager, network, leaderManager, Set.of(CORE_1), () -> IncarnationTag.NONE);
    }

    @Nested
    class Voters {
        /// Red when: a registered listener is dropped, or the leader manager is not one of them.
        @Test
        void installVoters_newerEpoch_reachesEveryListenerAndTheLeaderManager() {
            var first = new CopyOnWriteArrayList<VoterConfiguration>();
            var second = new CopyOnWriteArrayList<VoterConfiguration>();

            node.onVoterConfiguration(first::add);
            node.onVoterConfiguration(second::add);
            install(voters(1, CORE_1));
            install(voters(4, CORE_1, CORE_2, CORE_3));
            assertThat(first).containsExactly(voters(1, CORE_1), voters(4, CORE_1, CORE_2, CORE_3));
            assertThat(second).isEqualTo(first);
            assertThat(node.voterConfiguration()).isEqualTo(Option.some(voters(4, CORE_1, CORE_2, CORE_3)));
            verify(leaderManager).installVoterConfiguration(voters(1, CORE_1));
            verify(leaderManager).installVoterConfiguration(voters(4, CORE_1, CORE_2, CORE_3));
        }

        /// Red when: a late listener is not replayed the held roster and waits for a change that may never come.
        @Test
        void onVoterConfiguration_afterAnInstall_getsTheHeldRosterOnce() {
            var late = new CopyOnWriteArrayList<VoterConfiguration>();

            install(voters(2, CORE_1));
            node.onVoterConfiguration(late::add);
            assertThat(late).containsExactly(voters(2, CORE_1));
        }

        /// Epoch 0 is the genesis roster and must install over "none held".
        @Test
        void installVoters_epochZeroOverNone_isInstalled() {
            install(voters(0, CORE_1));
            assertThat(node.voterConfiguration()).isEqualTo(Option.some(voters(0, CORE_1)));
        }

        @Test
        void installVoters_olderEpoch_changesNothingAndNotifiesNobody() {
            var seen = seenAfter(voters(3, CORE_1, CORE_2));

            install(voters(2, CORE_3));
            assertHeldAndUnnotified(seen, voters(3, CORE_1, CORE_2));
        }

        @Test
        void installVoters_sameRosterAgain_notifiesNobody() {
            var seen = seenAfter(voters(3, CORE_1, CORE_2));

            install(voters(3, CORE_1, CORE_2));
            assertHeldAndUnnotified(seen, voters(3, CORE_1, CORE_2));
        }

        /// Red when: the same-epoch check is removed and a conflicting roster is taken as "nothing new".
        @Test
        void installVoters_sameEpochDifferentRoster_isRefusedAndTheHeldOneStays() {
            var seen = seenAfter(voters(3, CORE_1, CORE_2));
            var refusal = failure(node.installVoters(Option.some(voters(3, CORE_1, CORE_3))));

            assertThat(refusal).isEqualTo(ReconfigurationError.INCOMPATIBLE_EPOCH);
            assertHeldAndUnnotified(seen, voters(3, CORE_1, CORE_2));
        }

        /// A directory without voters is normal while a core boots: none is held, no listener fires, and the first real roster does fire.
        @Test
        void installVoters_noneThenARoster_firesOnlyForTheRoster() {
            var seen = new CopyOnWriteArrayList<VoterConfiguration>();

            node.onVoterConfiguration(seen::add);
            node.installVoters(Option.none()).onFailure(cause -> fail(cause.message()));
            assertThat(node.voterConfiguration()).isEqualTo(Option.none());
            assertThat(seen).isEmpty();
            verify(leaderManager, never()).installVoterConfiguration(any());
            install(voters(1, CORE_1));
            assertThat(seen).containsExactly(voters(1, CORE_1));
        }

        /// The factory refuses an empty roster, the record constructor does not. Red when: it is installed as an electorate.
        @Test
        void installVoters_emptyRoster_installsNothing() {
            var seen = new CopyOnWriteArrayList<VoterConfiguration>();

            node.onVoterConfiguration(seen::add);
            node.installVoters(Option.some(new VoterConfiguration(1,
                                                                  new ClusterConfig(List.of()))))
                .onFailure(cause -> fail(cause.message()));
            assertThat(node.voterConfiguration()).isEqualTo(Option.none());
            assertThat(seen).isEmpty();
        }

        /// Red when: a throwing listener ends the notification, and every later listener misses the roster.
        @Test
        void installVoters_throwingListener_doesNotStopTheNextOne() {
            var seen = new CopyOnWriteArrayList<VoterConfiguration>();

            node.onVoterConfiguration(_ -> {
                throw new IllegalStateException("listener");
            });
            node.onVoterConfiguration(seen::add);
            install(voters(1, CORE_1));
            assertThat(seen).containsExactly(voters(1, CORE_1));
        }

        /// Red when: the relay membership is a snapshot, or answers yes while no roster is held.
        @Test
        void proposalRelayMembership_followsTheHeldRoster() {
            var membership = relayMembership();

            assertThat(membership.test(CORE_1)).isFalse();
            install(voters(1, CORE_1));
            assertThat(membership.test(CORE_1)).isTrue();
            assertThat(membership.test(CORE_2)).isFalse();
            install(voters(2, CORE_2));
            assertThat(membership.test(CORE_1)).isFalse();
            assertThat(membership.test(CORE_2)).isTrue();
        }

        private List<VoterConfiguration> seenAfter(VoterConfiguration held) {
            install(held);
            var seen = new CopyOnWriteArrayList<VoterConfiguration>();

            node.onVoterConfiguration(seen::add);
            seen.clear();

            return seen;
        }

        private void assertHeldAndUnnotified(List<VoterConfiguration> seen, VoterConfiguration held) {
            assertThat(seen).isEmpty();
            assertThat(node.voterConfiguration()).isEqualTo(Option.some(held));
        }

        @SuppressWarnings("unchecked")
        private Predicate<NodeId> relayMembership() {
            var captor = ArgumentCaptor.forClass(Predicate.class);

            verify(network).setProposalRelayMembership(captor.capture());

            return captor.getValue();
        }
    }

    @Nested
    class Restore {
        /// Red when: the listeners are not called. A restore can run more than once per process.
        @Test
        void completeRestore_eachTime_firesEveryListener() {
            var first = new AtomicInteger();
            var second = new AtomicInteger();

            node.onStateRestored(first::incrementAndGet);
            node.onStateRestored(second::incrementAndGet);
            assertThat(first).hasValue(0);
            node.completeRestore();
            node.completeRestore();
            assertThat(first).hasValue(2);
            assertThat(second).hasValue(2);
        }

        @Test
        void completeRestore_throwingListener_doesNotStopTheNextOne() {
            var fired = new AtomicInteger();

            node.onStateRestored(() -> {
                throw new IllegalStateException("listener");
            });
            node.onStateRestored(fired::incrementAndGet);
            node.completeRestore();
            assertThat(fired).hasValue(1);
        }

        @Test
        void isPendingCatchUp_isFalseBeforeAndAfterARestore() {
            assertThat(node.isPendingCatchUp()).isFalse();
            node.completeRestore();
            assertThat(node.isPendingCatchUp()).isFalse();
        }
    }

    @Nested
    class CoreDirectory {
        /// Red when: only one of the two consumers of the directory is updated.
        @Test
        void installCoreDirectory_newCores_replacesTheLeaderDirectoryAndTheForwardTarget() {
            node.installCoreDirectory(List.of(CORE_2)).onFailure(cause -> fail(cause.message()));
            node.apply(commands());
            verify(leaderManager).installPassiveCoreDirectory(List.of(CORE_2));
            assertThat(targets).containsExactly(CORE_2);
        }

        /// Routing only: a directory says where the cores are, never who votes.
        @Test
        void installCoreDirectory_neverInstallsVoters() {
            node.installCoreDirectory(List.of(CORE_1, CORE_2)).onFailure(cause -> fail(cause.message()));
            assertThat(node.voterConfiguration()).isEqualTo(Option.none());
            verify(leaderManager, never()).installVoterConfiguration(any());
        }

        @Test
        void installCoreDirectory_withSelf_isRefusedAndTheOldTargetStays() {
            assertThat(failure(node.installCoreDirectory(List.of(CORE_2, SELF)))).isEqualTo(ReconfigurationError.NOT_PASSIVE_CLIENT);
            assertUnchangedDirectory();
        }

        @Test
        void installCoreDirectory_empty_isRefusedAndTheOldTargetStays() {
            failure(node.installCoreDirectory(List.of()));
            assertUnchangedDirectory();
        }

        private void assertUnchangedDirectory() {
            node.apply(commands());
            verify(leaderManager, never()).installPassiveCoreDirectory(any());
            assertThat(targets).containsExactly(CORE_1);
        }
    }

    @Nested
    class ForwardingAndLifecycle {
        /// Red when: the node answers for the core. The send itself succeeded, and that is not an answer.
        @Test
        void apply_isForwardedToACoreAndCompletesOnlyByItsResponse() {
            var pending = node.<String> apply(commands());

            assertThat(targets).containsExactly(CORE_1);
            assertThat(sent.getFirst().commands()).isEqualTo(commands());
            assertThat(pending.isResolved()).isFalse();
            node.onForwardApplyResponse(ForwardApplyResponse.forwardApplyResponse(CORE_1,
                                                                                  sent.getFirst().correlationId(),
                                                                                  List.of("ok")));
            pending.await(timeSpan(10).seconds())
                   .onFailure(cause -> fail(cause.message()))
                   .onSuccess(results -> assertThat(results).containsExactly("ok"));
        }

        /// Red when: the node leaves the submission id to the interface's default, which refuses every such write, or mints one of its own (#4333).
        @Test
        void apply_withASubmissionId_isForwardedUnderTheCallersId() {
            var submission = CorrelationId.randomCorrelationId();

            node.<String> apply(submission, commands());
            assertThat(sent).hasSize(1);
            assertThat(sent.getFirst().submissionId()).isEqualTo(submission);
            assertThat(sent.getFirst().commands()).isEqualTo(commands());
        }

        @Test
        void start_startsTheNetworkBeforeTheTopology() {
            node.start().await().onFailure(cause -> fail(cause.message()));
            InOrder order = inOrder(network, topologyManager);

            order.verify(network).start();
            order.verify(topologyManager).start();
        }

        @Test
        void start_networkFailure_isReportedAndTheTopologyIsNotStarted() {
            var broken = Causes.cause("bind failed");

            when(network.start()).thenReturn(broken.promise());
            assertThat(failure(node.start().await())).isEqualTo(broken);
            verify(topologyManager, never()).start();
        }

        @Test
        void stop_stopsLeaderThenTopologyThenNetwork_andThePendingForwardIsOutcomeUnknown() {
            var pending = node.apply(commands());

            node.stop().await().onFailure(cause -> fail(cause.message()));
            InOrder order = inOrder(leaderManager, topologyManager, network);

            order.verify(leaderManager).stop();
            order.verify(topologyManager).stop();
            order.verify(network).stop();
            assertThat(failure(pending.await(timeSpan(10).seconds()))).isInstanceOf(ForwardingError.OutcomeUnknown.class);
        }

        /// Red when: the network's stop is chained on the topology's success, which leaves the listener bound.
        @Test
        void stop_topologyFailure_stillStopsTheNetworkAndIsReported() {
            var broken = Causes.cause("topology stop failed");

            when(topologyManager.stop()).thenReturn(broken.promise());
            assertThat(failure(node.stop().await())).isEqualTo(broken);
            verify(network).stop();
        }

        @Test
        void accessors_nameTheTransportTheNodeWasBuiltOver() {
            assertThat(node.self()).isEqualTo(SELF);
            assertThat(node.topologyManager()).isSameAs(topologyManager);
            assertThat(node.network()).isSameAs(network);
            assertThat(node.leaderManager()).isSameAs(leaderManager);
        }

        /// A worker never appears to drive an engine: none is reachable from its fields.
        @Test
        void fields_holdNoEngineAndNoRabiaNode() {
            assertThat(Stream.of(WorkerClusterNode.class.getDeclaredFields()).map(Field::getType)).isNotEmpty()
                      .noneMatch(RabiaEngine.class::isAssignableFrom)
                      .noneMatch(RabiaNode.class::isAssignableFrom);
        }
    }

    @Nested
    class Assembly {
        /// Red when: the zero-core check is removed; the worker then starts and refuses every write instead.
        @Test
        void assemble_onlySelfConfigured_isRefused() {
            assertThat(failure(assemble(List.of(info(SELF, 4801, Map.of()))))).isEqualTo(WorkerNodeError.NO_CORE_NODES);
        }

        @Test
        void assemble_noNodeConfigured_isRefused() {
            assertThat(failure(assemble(List.of()))).isEqualTo(WorkerNodeError.NO_CORE_NODES);
        }

        @Test
        void assemble_onlyWorkersConfigured_isRefused() {
            var worker = Map.of(NodeInfo.LABEL_ROLE, "worker");

            assertThat(failure(assemble(List.of(info(SELF, 4801, worker), info(CORE_1, 4802, worker))))).isEqualTo(WorkerNodeError.NO_CORE_NODES);
        }

        /// Red when: a sealed hierarchy lost a route, which the router refuses at boot.
        @Test
        void assemble_routes_areAcceptedByTheRouterAndCarryNoEngineMessage() {
            var routes = assembled().routes();

            RabiaNode.buildAndWireRouter(DelegateRouter.delegate(), routes).onFailure(cause -> fail(cause.message()));
            assertThat(routes.stream().<Class<?>> map(Entry::type)).containsExactlyInAnyOrder(NetworkMessage.class,
                                                                                              NetworkServiceMessage.class,
                                                                                              TransportObservation.class,
                                                                                              ClusterStateNotification.class,
                                                                                              ForwardApplyResponse.class);
            assertThat(routes.stream().flatMap(WorkerClusterNodeTest::messageTypes)).noneMatch(RabiaProtocolMessage.class::isAssignableFrom);
        }

        @Test
        void assemble_beforeAnyLeaderIsKnown_hasNoLeaderAndNoVoters() {
            var assembled = assembled().node();

            assertThat(assembled.self()).isEqualTo(SELF);
            assertThat(assembled.leaderManager().leader()).isEqualTo(Option.none());
            assertThat(assembled.leaderManager().isLeader()).isFalse();
            assertThat(assembled.voterConfiguration()).isEqualTo(Option.none());
        }

        /// Red when: the response route does nothing; every forwarded write of a worker then waits out its bound. The node is never
        /// started, so the only answer is the one routed here; the first forward carries correlation id 1.
        @Test
        void assemble_responseRoute_completesThePendingForward() {
            var assembled = assembled();
            var router = routed(assembled);
            var pending = assembled.node().<String> apply(commands());

            assertThat(pending.isResolved()).isFalse();
            router.route(ForwardApplyResponse.forwardApplyResponse(CORE_1, 1L, List.of("ok")));
            pending.await(timeSpan(10).seconds())
                   .onFailure(cause -> fail(cause.message()))
                   .onSuccess(results -> assertThat(results).containsExactly("ok"));
        }

        /// Red when: a worker's leader manager believes consensus is ready; it then leaves the wait for a quorum's leader and heads
        /// for an election. The step towards a proposal is logged synchronously, 3 s before the proposal itself, so the log is
        /// what is asserted. The ready manager is the control: it does take that step on the same event.
        @Test
        void assemble_clusterActive_neverHeadsForAProposal() {
            var worker = routed(assembled());
            var ready = LeaderManager.leaderManager(SELF,
                                                    DelegateRouter.delegate(),
                                                    (_, _) -> WorkerNodeError.NO_CONSENSUS_ENGINE.promise(),
                                                    List.of(),
                                                    () -> 0L,
                                                    () -> true,
                                                    Option::none,
                                                    _ -> false);

            assertThat(proposalStepsDuring(() -> worker.route(ClusterStateNotification.active()))).as("the worker proposes nothing")
                      .isEmpty();
            assertThat(proposalStepsDuring(() -> ready.watchClusterState(ClusterStateNotification.active()))).as("control: a ready manager heads for a proposal")
                      .hasSize(1);
            ready.stop();
        }

        private List<String> proposalStepsDuring(Runnable event) {
            try (var capture = LogCapture.capture(ELECTION_LOGGER, Level.INFO, true)) {
                event.run();

                return capture.messages()
                              .stream()
                              .filter(step -> step.contains("deferring leader-proposal"))
                              .toList();
            }
        }

        private DelegateRouter routed(WorkerClusterNode.Assembled<Cmd> assembled) {
            var router = DelegateRouter.delegate();

            RabiaNode.buildAndWireRouter(router, assembled.routes()).onFailure(cause -> fail(cause.message()));

            return router;
        }

        private WorkerClusterNode.Assembled<Cmd> assembled() {
            return assemble(List.of(info(SELF, 4801, Map.of(NodeInfo.LABEL_ROLE, "worker")),
                                    info(CORE_1, 4802, Map.of()))).unwrap();
        }

        private Result<WorkerClusterNode.Assembled<Cmd>> assemble(List<NodeInfo> configured) {
            var topology = new TopologyConfig(SELF, 1, timeSpan(1).seconds(), timeSpan(1).seconds(), configured);

            return WorkerClusterNode.assemble(topology,
                                              DelegateRouter.delegate(),
                                              mock(Serializer.class),
                                              mock(Deserializer.class),
                                              tls(),
                                              () -> 0L,
                                              _ -> false,
                                              Option::none,
                                              _ -> false,
                                              GenerationSnapshotSource.noop(),
                                              () -> IncarnationTag.NONE);
        }
    }

    private void install(VoterConfiguration configuration) {
        node.installVoters(Option.some(configuration)).onFailure(cause -> fail(cause.message()));
    }

    private static VoterConfiguration voters(long epoch, NodeId... members) {
        return VoterConfiguration.voterConfiguration(epoch,
                                                     List.of(members))
                                 .unwrap();
    }

    private static Stream<Class<?>> messageTypes(Entry<?> entry) {
        return entry.entries()
                    .map(route -> route.first());
    }

    private static List<Cmd> commands() {
        return List.of(new Cmd("put"));
    }

    private static Cause failure(Result<?> result) {
        return switch (result) {
            case Result.Failure<?> failure -> failure.cause();
            case Result.Success<?> success -> fail("expected a failure, got " + success.value());
        };
    }

    private static NodeInfo info(NodeId id, int port, Map<String, String> labels) {
        return NodeInfo.nodeInfo(id,
                                 NodeAddress.nodeAddress("localhost", port).unwrap(),
                                 labels);
    }

    private static TlsConfig tls() {
        var provider = SelfSignedCertificateProvider.selfSignedCertificateProvider("worker-node-test".getBytes(StandardCharsets.UTF_8)).unwrap();

        return TlsConfig.fromProvider(provider,
                                      SELF.id(),
                                      "localhost")
                        .unwrap();
    }
}
