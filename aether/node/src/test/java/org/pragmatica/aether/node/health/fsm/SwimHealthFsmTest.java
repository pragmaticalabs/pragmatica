// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.health.fsm;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.pragmatica.aether.metrics.observation.PeerObservationStore;
import org.pragmatica.aether.slice.generation.Epoch;
import org.pragmatica.aether.slice.generation.HealthHint;
import org.pragmatica.cluster.metrics.HealthHintWire;
import org.pragmatica.cluster.metrics.PeerHealthObservation;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.NetworkServiceMessage;
import org.pragmatica.consensus.net.NodeInfo;
import org.pragmatica.consensus.topology.TopologyConfig;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.net.tcp.NodeAddress;
import org.pragmatica.serialization.Deserializer;
import org.pragmatica.serialization.Serializer;
import org.pragmatica.statemachine.Fsm;
import org.pragmatica.statemachine.FsmTestHarness;
import org.pragmatica.swim.GossipEncryptor;
import org.pragmatica.swim.SwimConfig;
import org.pragmatica.swim.SwimError;
import org.pragmatica.swim.SwimHealth;
import org.pragmatica.swim.SwimMember;
import org.pragmatica.swim.SwimMember.MemberState;
import org.pragmatica.swim.SwimMessage;
import org.pragmatica.swim.SwimProtocol;
import org.pragmatica.swim.SwimTestProtocols;
import org.pragmatica.swim.SwimTransport;

import java.net.InetSocketAddress;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// FSM-level tests for the SWIM health detector. Drives the FSM directly via
/// [`FsmTestHarness`] — no wall-clock sleeps, no UDP sockets.
///
/// Covers:
/// 1. Happy path through the lifecycle states.
/// 2. Events ignored in terminal / inapplicable states.
/// 3. Leader-routing: follower sees faulty-peer-is-current-leader and routes DisconnectNode.
///
/// Health verdicts are read from the context's [`PeerObservationStore`]. A subscriber is
/// registered in `buildHarness`, so `observedHealth` is a cumulative, append-ordered log —
/// `pushHealth` bypasses the internal buffer while any subscriber exists, which is why
/// `drainHealth()` is never used here.
class SwimHealthFsmTest {

    private static final NodeId SELF = new NodeId("node-1");
    private static final NodeId PEER_A = new NodeId("node-2");
    private static final NodeId PEER_B = new NodeId("node-3");

    private final List<NetworkServiceMessage.DisconnectNode> routedDisconnects = new ArrayList<>();
    private final List<PeerHealthObservation> observedHealth = new ArrayList<>();
    private PeerObservationStore observationStore;
    private FsmTestHarness<SwimHealthState, SwimHealthEvents> harness;
    private AtomicReference<SwimHealthContext> ctxRef;

    private void buildHarness(boolean isLeader) {
        routedDisconnects.clear();
        observedHealth.clear();
        observationStore = PeerObservationStore.peerObservationStore();
        observationStore.subscribeHealth(observedHealth::add);
        var router = MessageRouter.mutable();
        router.addRoute(NetworkServiceMessage.DisconnectNode.class, routedDisconnects::add);
        var topology = threeNodeTopology();
        Serializer serializer = Mockito.mock(Serializer.class);
        Deserializer deserializer = Mockito.mock(Deserializer.class);
        ctxRef = new AtomicReference<>();
        harness = FsmTestHarness.<SwimHealthState, SwimHealthEvents>harness(
                "swim-health-test",
                fsm -> buildInitialState(fsm, router, topology, serializer, deserializer, isLeader));
    }

    private SwimHealthState buildInitialState(Fsm<SwimHealthState, SwimHealthEvents> fsm,
                                              MessageRouter router,
                                              TopologyConfig topology,
                                              Serializer serializer,
                                              Deserializer deserializer,
                                              boolean isLeader) {
        var ctx = new SwimHealthContext(fsm,
                                        router,
                                        topology,
                                        serializer,
                                        deserializer,
                                        () -> Epoch.ZERO,
                                        () -> isLeader,
                                        observationStore,
                                        SwimConfig.DEFAULT);
        ctxRef.set(ctx);
        return ctx.stopped();
    }

    private List<HealthHintWire> hintsFor(NodeId peer) {
        return observedHealth.stream()
                             .filter(observation -> observation.peerId().equals(peer))
                             .map(PeerHealthObservation::hint)
                             .toList();
    }

    private static TopologyConfig threeNodeTopology() {
        var nodeSelf = NodeInfo.nodeInfo(SELF, NodeAddress.nodeAddress("127.0.0.1", 9001).unwrap());
        var nodeA = NodeInfo.nodeInfo(PEER_A, NodeAddress.nodeAddress("127.0.0.2", 9001).unwrap());
        var nodeB = NodeInfo.nodeInfo(PEER_B, NodeAddress.nodeAddress("127.0.0.3", 9001).unwrap());
        return new TopologyConfig(SELF, 3, timeSpan(1).seconds(), timeSpan(10).seconds(),
                                  List.of(nodeSelf, nodeA, nodeB));
    }

    @Nested
    class HappyPath {
        @Test
        void lifecycle_stoppedStartingRunningStopped() {
            buildHarness(false); // follower
            var ctx = ctxRef.get();
            assertThat(harness.state()).isInstanceOf(SwimHealthState.Stopped.class);

            harness.dispatch(new SwimHealthEvents.StartRequested(1L));
            assertThat(harness.state()).isInstanceOf(SwimHealthState.Starting.class);

            var swim = swimWithSeeds(PEER_A, PEER_B);
            harness.dispatch(new SwimHealthEvents.ProtocolReady(1L, swim, new StubTransport(),
                                                                 GossipEncryptor.none()));
            assertThat(harness.state()).isInstanceOf(SwimHealthState.Running.class);

            // FAULTY peers route a health hint but no longer change FSM state — Running stays Running.
            harness.dispatch(new SwimHealthEvents.PeerFaulty(faulty(PEER_A), true));
            harness.dispatch(new SwimHealthEvents.PeerFaulty(faulty(PEER_B), true));
            assertThat(harness.state()).isInstanceOf(SwimHealthState.Running.class);

            // PeerConnected keeps Running and re-asserts HEALTHY.
            harness.dispatch(new SwimHealthEvents.PeerConnected(PEER_A, Option.none()));
            assertThat(harness.state()).isInstanceOf(SwimHealthState.Running.class);

            harness.dispatch(new SwimHealthEvents.StopRequested());
            assertThat(harness.state()).isInstanceOf(SwimHealthState.Stopped.class);
            assertThat(ctx).isNotNull();
        }
    }

    @Nested
    class IgnoredEvents {
        /// #1308: this event used to be IGNORED here, which is exactly the leak — a `stop()` that beat
        /// an in-flight `start()` left the ready protocol and its BOUND transport with no owner. The
        /// state stays Stopped, but the event is now HANDLED and both are closed.
        ///
        /// The protocol is STARTED before the dispatch, unlike every other fixture protocol here:
        /// `SwimProtocol.stop()` on a never-started protocol returns `PROTOCOL_NOT_RUNNING` and
        /// touches nothing, so with an unstarted protocol the `swim().stop()` half of the cleanup
        /// could be deleted and this test stayed green (rev1343 M2). Started, the protocol owns a
        /// `SharedScheduler` fixed-rate tick; the pin is that the orphan cleanup already cancelled it,
        /// which a SECOND `stop()` reports as `PROTOCOL_NOT_RUNNING`. Without the cleanup that second
        /// stop succeeds — and outside this test the tick would run for the life of the JVM against a
        /// stopped transport.
        @Test
        void protocolReady_inStopped_stopsTheOrphanedProtocolAndTransport() {
            buildHarness(true);
            var transport = new StubTransport();
            var swim = swimWithSeeds();

            assertThat(swim.start().isSuccess()).as("fixture protocol must be running before the orphan lands").isTrue();

            try {
                harness.dispatch(new SwimHealthEvents.ProtocolReady(1L, swim,
                                                                     transport,
                                                                     GossipEncryptor.none()));

                assertThat(harness.state()).isInstanceOf(SwimHealthState.Stopped.class);
                assertThat(harness.transitions()).isEmpty();
                assertThat(harness.ignored()).isEmpty();
                assertThat(harness.handled()).hasSize(1);
                assertThat(harness.handled().getFirst().event())
                    .isInstanceOf(SwimHealthEvents.ProtocolReady.class);
                assertThat(transport.stopped())
                    .as("the orphaned transport must be closed, or its port stays bound")
                    .isTrue();
                assertThat(swim.stop())
                    .as("the orphaned protocol must already be stopped, or its fixed-rate tick leaks for the life of the JVM")
                    .isEqualTo(SwimError.General.PROTOCOL_NOT_RUNNING.result());
            } finally {
                swim.stop();
            }
        }

        @Test
        void startRequested_inStarting_isIgnored() {
            buildHarness(true);
            harness.dispatch(new SwimHealthEvents.StartRequested(1L));
            assertThat(harness.state()).isInstanceOf(SwimHealthState.Starting.class);

            harness.dispatch(new SwimHealthEvents.StartRequested(2L));

            assertThat(harness.state()).isInstanceOf(SwimHealthState.Starting.class);
            // Two dispatches: first transitioned Stopped→Starting, second was ignored.
            assertThat(harness.transitions()).hasSize(1);
            assertThat(harness.ignored()).hasSize(1);
        }
    }

    @Nested
    class StaleStart {
        /// A start's protocol that turns up while another start's protocol runs belongs to nobody. Ignored, it would leak its
        /// tick and its transport; it is closed, and the running one is left alone.
        @Test
        void protocolReady_inRunning_stopsTheOrphanAndLeavesTheRunningOneAlone() {
            buildHarness(true);
            var running = swimWithSeeds();
            var runningTransport = new StubTransport();
            var orphan = swimWithSeeds();
            var orphanTransport = new StubTransport();

            assertThat(running.start().isSuccess()).as("control: the running protocol is started").isTrue();
            assertThat(orphan.start().isSuccess()).as("control: the orphan is started").isTrue();

            try {
                harness.dispatch(new SwimHealthEvents.StartRequested(2L));
                harness.dispatch(new SwimHealthEvents.ProtocolReady(2L, running, runningTransport, GossipEncryptor.none()));
                harness.dispatch(new SwimHealthEvents.ProtocolReady(1L, orphan, orphanTransport, GossipEncryptor.none()));

                assertThat(harness.state()).isInstanceOfSatisfying(SwimHealthState.Running.class,
                                                                   state -> assertThat(state.swim()).isSameAs(running));
                assertThat(orphanTransport.stopped()).as("the orphan's transport is closed").isTrue();
                assertThat(orphan.stop()).as("the orphan's protocol is already stopped")
                                         .isEqualTo(SwimError.General.PROTOCOL_NOT_RUNNING.result());
                assertThat(runningTransport.stopped()).as("the running transport is untouched").isFalse();
                assertThat(running.stop().isSuccess()).as("the running protocol was still running").isTrue();
            } finally {
                orphan.stop();
                running.stop();
            }
        }

        @Test
        void protocolReady_ofAnotherStart_inStarting_isClosedAndNotAdopted() {
            buildHarness(true);
            var orphanTransport = new StubTransport();
            var ownTransport = new StubTransport();

            harness.dispatch(new SwimHealthEvents.StartRequested(2L));
            harness.dispatch(new SwimHealthEvents.ProtocolReady(1L, swimWithSeeds(), orphanTransport, GossipEncryptor.none()));

            assertThat(harness.state()).isInstanceOf(SwimHealthState.Starting.class);
            assertThat(orphanTransport.stopped()).as("the orphan's transport is closed").isTrue();

            harness.dispatch(new SwimHealthEvents.ProtocolReady(2L, swimWithSeeds(), ownTransport, GossipEncryptor.none()));

            assertThat(harness.state()).as("the start's own protocol is adopted").isInstanceOf(SwimHealthState.Running.class);
            assertThat(ownTransport.stopped()).isFalse();
        }

        @Test
        void startFailed_ofAnotherStart_inStarting_isIgnored() {
            buildHarness(true);

            harness.dispatch(new SwimHealthEvents.StartRequested(2L));
            harness.dispatch(new SwimHealthEvents.StartFailed(1L));

            assertThat(harness.state()).isInstanceOf(SwimHealthState.Starting.class);

            harness.dispatch(new SwimHealthEvents.StartFailed(2L));

            assertThat(harness.state()).as("the start's own failure ends it").isInstanceOf(SwimHealthState.Stopped.class);
        }
    }

    @Nested
    class StopBeforeStart {
        /// A `stop()` that arrives before any `start()` used to be ignored in the initial Stopped state,
        /// so a later `start()` moved to Starting and SWIM bound its UDP port with nothing left to stop it.
        /// The early stop is terminal: the later start is refused and the detector never leaves the
        /// stopped side (neither Starting nor Running).
        @Test
        void startRequested_afterStopBeforeStart_isRefused() {
            buildHarness(true);

            harness.dispatch(new SwimHealthEvents.StopRequested());
            harness.dispatch(new SwimHealthEvents.StartRequested(1L));

            assertThat(harness.state())
                .as("a stop that beat the first start must not be undone by that start")
                .isNotInstanceOf(SwimHealthState.Starting.class)
                .isNotInstanceOf(SwimHealthState.Running.class);
        }

        /// The start already in flight when the refusal happens still produces a ProtocolReady; it must
        /// be closed as an orphan, not adopted.
        @Test
        void protocolReady_afterStopBeforeStart_stopsTheOrphanAndStaysStopped() {
            buildHarness(true);
            var transport = new StubTransport();

            harness.dispatch(new SwimHealthEvents.StopRequested());
            harness.dispatch(new SwimHealthEvents.StartRequested(1L));
            harness.dispatch(new SwimHealthEvents.ProtocolReady(1L, swimWithSeeds(), transport, GossipEncryptor.none()));

            assertThat(harness.state()).isNotInstanceOf(SwimHealthState.Running.class);
            assertThat(transport.stopped()).as("the late transport must be closed").isTrue();
        }

        /// `closed` latches ANY stop that reaches an open Stopped, so a SECOND stop of a restarted-then-
        /// stopped detector (stop, stop, start) also refuses the start. Nothing in production stops twice;
        /// this pins the behaviour rather than leaving it implicit.
        @Test
        void startRequested_afterTwoStops_isRefused() {
            buildHarness(true);
            harness.dispatch(new SwimHealthEvents.StartRequested(1L));
            harness.dispatch(new SwimHealthEvents.ProtocolReady(1L, swimWithSeeds(), new StubTransport(), GossipEncryptor.none()));
            harness.dispatch(new SwimHealthEvents.StopRequested());
            harness.dispatch(new SwimHealthEvents.StopRequested());

            harness.dispatch(new SwimHealthEvents.StartRequested(1L));

            assertThat(harness.state()).isNotInstanceOf(SwimHealthState.Starting.class)
                                       .isNotInstanceOf(SwimHealthState.Running.class);
        }

        /// A StartFailed arriving in the closed state (a start that was in flight) is ignored and must
        /// not reopen the latch: the later start is still refused.
        @Test
        void startFailed_inClosed_isIgnoredAndTheLatchHolds() {
            buildHarness(true);
            harness.dispatch(new SwimHealthEvents.StopRequested());

            harness.dispatch(new SwimHealthEvents.StartFailed(1L));
            harness.dispatch(new SwimHealthEvents.StartRequested(1L));

            assertThat(harness.state()).isInstanceOf(SwimHealthState.Stopped.class);
            assertThat(harness.ignored().stream().map(e -> e.event()))
                .anyMatch(SwimHealthEvents.StartFailed.class::isInstance);
        }

        /// Scope of the terminal stop: a stop of a RUNNING detector keeps the ordinary restart semantics.
        @Test
        void startRequested_afterStopOfRunningDetector_restarts() {
            buildHarness(true);
            harness.dispatch(new SwimHealthEvents.StartRequested(1L));
            harness.dispatch(new SwimHealthEvents.ProtocolReady(1L, swimWithSeeds(), new StubTransport(), GossipEncryptor.none()));
            harness.dispatch(new SwimHealthEvents.StopRequested());

            harness.dispatch(new SwimHealthEvents.StartRequested(1L));

            assertThat(harness.state()).isInstanceOf(SwimHealthState.Starting.class);
        }
    }

    @Nested
    class HandledObservability {
        @Test
        void peerJoined_inRunning_recordsHandledNotIgnored() {
            buildHarness(true);
            harness.dispatch(new SwimHealthEvents.StartRequested(1L));
            harness.dispatch(new SwimHealthEvents.ProtocolReady(1L, swimWithSeeds(),
                                                                 new StubTransport(),
                                                                 GossipEncryptor.none()));
            assertThat(harness.state()).isInstanceOf(SwimHealthState.Running.class);

            harness.dispatch(new SwimHealthEvents.PeerJoined(faulty(PEER_A)));

            // The arm performs a side effect (a log line, no HEALTHY hint) without changing
            // state. It MUST be observed as `handled`, not as `ignored`, so dashboards count it.
            assertThat(harness.handled()).hasSize(1);
            assertThat(harness.handled().getFirst().event())
                .isInstanceOf(SwimHealthEvents.PeerJoined.class);
            assertThat(harness.ignored().stream()
                              .filter(i -> i.event() instanceof SwimHealthEvents.PeerJoined))
                .isEmpty();
        }

        @Test
        void peerSuspectAndReportHint_inRunning_recordedAsHandled() {
            buildHarness(true);
            harness.dispatch(new SwimHealthEvents.StartRequested(1L));
            harness.dispatch(new SwimHealthEvents.ProtocolReady(1L, swimWithSeeds(),
                                                                 new StubTransport(),
                                                                 GossipEncryptor.none()));

            harness.dispatch(new SwimHealthEvents.PeerSuspect(faulty(PEER_A)));
            harness.dispatch(new SwimHealthEvents.ReportHint(PEER_B, HealthHint.HEALTHY));

            // Both arms produce `handled` records, no `ignored`.
            assertThat(harness.handled()).hasSize(2);
            assertThat(harness.handled().get(0).event()).isInstanceOf(SwimHealthEvents.PeerSuspect.class);
            assertThat(harness.handled().get(1).event()).isInstanceOf(SwimHealthEvents.ReportHint.class);
        }
    }

    @Nested
    class LeaderRouting {
        @Test
        void follower_running_peerFaultyIsCurrentLeader_doesNotRouteDisconnect() throws InterruptedException {
            // RC1-9 audit Step 3: the follower-for-dead-leader `routeDisconnect` branch
            // is gone. Eviction now flows post-consensus via MembershipDecision.NodeRemoved
            // after the leader (re-elected) writes DECOMMISSIONED. The FAULTY observation
            // still drives the leader-side aggregation path (`bufferHealthObservation`)
            // so re-election can complete.
            buildHarness(false); // follower
            harness.dispatch(new SwimHealthEvents.StartRequested(1L));
            harness.dispatch(new SwimHealthEvents.ProtocolReady(1L, swimWithSeeds(),
                                                                 new StubTransport(),
                                                                 GossipEncryptor.none()));
            harness.dispatch(new SwimHealthEvents.LeaderChanged(Option.some(PEER_A)));
            assertThat(harness.state()).isInstanceOf(SwimHealthState.Running.class);
            assertThat(((SwimHealthState.Running) harness.state()).currentLeader())
                .isEqualTo(Option.some(PEER_A));
            routedDisconnects.clear();

            harness.dispatch(new SwimHealthEvents.PeerFaulty(faulty(PEER_A), true));
            Thread.sleep(50);

            assertThat(routedDisconnects).isEmpty();
        }

        @Test
        void follower_running_peerFaultyIsNotCurrentLeader_doesNotRouteDisconnect() {
            buildHarness(false); // follower
            harness.dispatch(new SwimHealthEvents.StartRequested(1L));
            harness.dispatch(new SwimHealthEvents.ProtocolReady(1L, swimWithSeeds(),
                                                                 new StubTransport(),
                                                                 GossipEncryptor.none()));
            harness.dispatch(new SwimHealthEvents.LeaderChanged(Option.some(PEER_B)));
            routedDisconnects.clear();

            harness.dispatch(new SwimHealthEvents.PeerFaulty(faulty(PEER_A), true));

            // Follower, faulty peer is NOT the leader — buffered upstream, no DisconnectNode.
            assertThat(routedDisconnects).isEmpty();
        }

        @Test
        void leaderChanged_updatesRunningStateCurrentLeader() {
            buildHarness(false);
            harness.dispatch(new SwimHealthEvents.StartRequested(1L));
            harness.dispatch(new SwimHealthEvents.ProtocolReady(1L, swimWithSeeds(),
                                                                 new StubTransport(),
                                                                 GossipEncryptor.none()));
            assertThat(((SwimHealthState.Running) harness.state()).currentLeader())
                .isEqualTo(Option.<NodeId>none());

            harness.dispatch(new SwimHealthEvents.LeaderChanged(Option.some(PEER_A)));

            assertThat(harness.state()).isInstanceOf(SwimHealthState.Running.class);
            assertThat(((SwimHealthState.Running) harness.state()).currentLeader())
                .isEqualTo(Option.some(PEER_A));
        }
    }

    /// Resurrection guard (SWIM dead-node-revival fix). A bare gossip join/announce carries
    /// NO reachability proof — it must NOT assert HEALTHY. HEALTHY arrives only via a real
    /// `PeerConnected` (QUIC connection) or a probe-ack.
    @Nested
    class ResurrectionGuard {
        @Test
        void peerJoined_inRunning_writesNoHealthyObservation() {
            buildHarness(false);
            harness.dispatch(new SwimHealthEvents.StartRequested(1L));
            harness.dispatch(new SwimHealthEvents.ProtocolReady(1L, swimWithSeeds(),
                                                                 new StubTransport(),
                                                                 GossipEncryptor.none()));
            assertThat(harness.state()).isInstanceOf(SwimHealthState.Running.class);

            harness.dispatch(new SwimHealthEvents.PeerJoined(faulty(PEER_A)));

            // Bare join must NOT record a HEALTHY observation for the unreachable peer.
            assertThat(hintsFor(PEER_A))
                .as("bare gossip PeerJoined must not assert HEALTHY")
                .doesNotContain(HealthHintWire.HEALTHY);
        }

        @Test
        void peerJoined_inStoppedOrStarting_writesNoHealthyObservation() {
            buildHarness(false);
            // Stopped: bare join, no observation.
            harness.dispatch(new SwimHealthEvents.PeerJoined(faulty(PEER_A)));
            // Starting: bare join, no observation.
            harness.dispatch(new SwimHealthEvents.StartRequested(1L));
            harness.dispatch(new SwimHealthEvents.PeerJoined(faulty(PEER_B)));

            assertThat(hintsFor(PEER_A))
                .as("bare join in Stopped must not assert HEALTHY")
                .doesNotContain(HealthHintWire.HEALTHY);
            assertThat(hintsFor(PEER_B))
                .as("bare join in Starting must not assert HEALTHY")
                .doesNotContain(HealthHintWire.HEALTHY);
        }

        @Test
        void peerConnected_inRunning_writesHealthyObservation_butDoesNotPromoteMembership() {
            // Death-ward-only layering: a completed QUIC channel (PeerConnected) for a KNOWN
            // member must NOT promote SWIM membership. SWIM membership goes ALIVE exclusively via
            // a probe-ack — transport may report death, never life. PeerConnected only records a
            // HEALTHY observation, clearing any stale SUSPECTED/FAULTY entry the leader's
            // SwimHintsRegistry still holds (leader-side hint hygiene, not promotion).
            buildHarness(false);
            harness.dispatch(new SwimHealthEvents.StartRequested(1L));
            var swim = swimWithSeeds(PEER_A);
            harness.dispatch(new SwimHealthEvents.ProtocolReady(1L, swim,
                                                                 new StubTransport(),
                                                                 GossipEncryptor.none()));
            assertThat(harness.state()).isInstanceOf(SwimHealthState.Running.class);

            harness.dispatch(new SwimHealthEvents.PeerConnected(PEER_A, Option.none()));

            assertThat(swim.healthOf(PEER_A))
                .as("PeerConnected must NOT promote a known member's SWIM membership to HEALTHY — SWIM probe-ack is the sole recovery authority")
                .isNotEqualTo(SwimHealth.HEALTHY);
            assertThat(hintsFor(PEER_A))
                .as("PeerConnected for a known member records a HEALTHY observation to clear stale leader-side suspicion")
                .contains(HealthHintWire.HEALTHY);
        }

        @Test
        void runningPeerConnected_knownSuspectMember_writesHealthyObservationClearingSuspicion() {
            // 02-chaos readiness-latency root: a node briefly SWIM-SUSPECTED during kill
            // turbulence gets a SUSPECTED hint in the leader's SwimHintsRegistry. When the node
            // recovers, a real QUIC PeerConnected for that KNOWN member must record a HEALTHY
            // observation that clears the stale SUSPECTED entry — otherwise the generation
            // projector stays DEGRADED until the hint's TTL expires.
            buildHarness(true);
            harness.dispatch(new SwimHealthEvents.StartRequested(1L));
            var swim = swimWithSeeds(PEER_A);
            harness.dispatch(new SwimHealthEvents.ProtocolReady(1L, swim,
                                                                 new StubTransport(),
                                                                 GossipEncryptor.none()));
            assertThat(harness.state()).isInstanceOf(SwimHealthState.Running.class);

            // The peer is briefly suspected — a SUSPECTED observation is stamped.
            harness.dispatch(new SwimHealthEvents.PeerSuspect(faulty(PEER_A)));
            assertThat(hintsFor(PEER_A))
                .as("PeerSuspect stamps a SUSPECTED observation")
                .contains(HealthHintWire.SUSPECTED);

            // The peer recovers — a real QUIC connection lands.
            harness.dispatch(new SwimHealthEvents.PeerConnected(PEER_A, Option.none()));

            assertThat(hintsFor(PEER_A).getLast())
                .as("PeerConnected for the recovered known member records HEALTHY, clearing the stale SUSPECTED")
                .isEqualTo(HealthHintWire.HEALTHY);
        }

        @Test
        void bareJoinAfterFaulty_doesNotEraseFaultyEvidence_andDoesNotHeal() {
            // A FAULTY peer rejoining by gossip must NOT be auto-healed: no HEALTHY observation,
            // and the prior FAULTY evidence is preserved (the last observation for the peer is FAULTY).
            buildHarness(false);
            harness.dispatch(new SwimHealthEvents.StartRequested(1L));
            // Seed 2 peers so a single PeerFaulty does NOT trip the local-disconnect majority
            // guard (threshold is > totalMembers/2): it routes a real FAULTY observation instead.
            harness.dispatch(new SwimHealthEvents.ProtocolReady(1L, swimWithSeeds(PEER_A, PEER_B),
                                                                 new StubTransport(),
                                                                 GossipEncryptor.none()));
            assertThat(harness.state()).isInstanceOf(SwimHealthState.Running.class);

            // Establish FAULTY evidence for PEER_A.
            harness.dispatch(new SwimHealthEvents.PeerFaulty(faulty(PEER_A), true));
            assertThat(harness.state())
                .as("a single faulty peer must not trip the local-disconnect guard with 2 seeds")
                .isInstanceOf(SwimHealthState.Running.class);
            assertThat(hintsFor(PEER_A))
                .as("PeerFaulty must record a FAULTY observation")
                .contains(HealthHintWire.FAULTY);

            // Stale gossip re-announces PEER_A as joined — must NOT heal it.
            harness.dispatch(new SwimHealthEvents.PeerJoined(faulty(PEER_A)));

            assertThat(hintsFor(PEER_A))
                .as("bare join after FAULTY must not record HEALTHY (no resurrection)")
                .doesNotContain(HealthHintWire.HEALTHY);
            assertThat(hintsFor(PEER_A).getLast())
                .as("FAULTY evidence preserved: last recorded observation stays FAULTY")
                .isEqualTo(HealthHintWire.FAULTY);
        }

        @Test
        void peerFaulty_secondHand_stillWritesFaultyObservation_gatingIsUpstream() {
            // P1: the SwimHealthState death-path is provenance-AGNOSTIC by design — the
            // co-confirmation gate lives upstream in SwimProtocol, so every PeerFaulty that
            // reaches the FSM (firstHand OR a locally-corroborated second-hand verdict) is a
            // genuine death verdict and records the FAULTY observation. A second-hand
            // (firstHand=false) PeerFaulty therefore still records FAULTY here.
            buildHarness(false);
            harness.dispatch(new SwimHealthEvents.StartRequested(1L));
            harness.dispatch(new SwimHealthEvents.ProtocolReady(1L, swimWithSeeds(PEER_A, PEER_B),
                                                                 new StubTransport(),
                                                                 GossipEncryptor.none()));
            assertThat(harness.state()).isInstanceOf(SwimHealthState.Running.class);

            harness.dispatch(new SwimHealthEvents.PeerFaulty(faulty(PEER_A), false));

            assertThat(hintsFor(PEER_A))
                .as("a corroborated second-hand PeerFaulty reaching the FSM still records a FAULTY observation")
                .contains(HealthHintWire.FAULTY);
        }
    }

    // --- Helpers ---

    private static SwimMember faulty(NodeId peer) {
        return SwimMember.swimMember(peer, MemberState.FAULTY, 0,
                                     new InetSocketAddress("127.0.0.99", 9001));
    }

    /// Build a real SWIM protocol seeded with the listed peers. The protocol is NOT started, so
    /// no tick thread is scheduled; membership is populated purely via `addSeedMember`.
    private static SwimProtocol swimWithSeeds(NodeId... peers) {
        var protocol = SwimTestProtocols.swimProtocol(SwimConfig.DEFAULT, new StubTransport(),
                                                  noopListener(), SELF,
                                                  new InetSocketAddress("127.0.0.1", 9101)).unwrap();
        for (var peer : peers) {
            protocol.addSeedMember(peer, new InetSocketAddress("127.0.0.99", 9101));
        }
        return protocol;
    }

    private static org.pragmatica.swim.SwimMembershipListener noopListener() {
        return new org.pragmatica.swim.SwimMembershipListener() {
            @Override public void onMemberJoined(SwimMember member) {}
            @Override public void onMemberSuspect(SwimMember member) {}
            @Override public void onMemberFaulty(SwimMember member, boolean firstHand) {}
            @Override public void onMemberLeft(NodeId nodeId) {}
        };
    }

    /// Minimal SwimTransport stub — all operations return successful Promises; no I/O. Records
    /// whether it was stopped, which is what pins the #1308 orphaned-protocol close.
    private static final class StubTransport implements SwimTransport {
        private final AtomicBoolean stopped = new AtomicBoolean();

        @Override
        public Promise<Unit> send(InetSocketAddress target, SwimMessage message) {
            return Promise.unitPromise();
        }

        @Override
        public Promise<Unit> start(SwimMessageHandler handler) {
            return Promise.unitPromise();
        }

        @Override
        public Promise<Unit> stop() {
            stopped.set(true);

            return Promise.unitPromise();
        }

        boolean stopped() {
            return stopped.get();
        }
    }

}
